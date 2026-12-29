package com.dialbird.app.data.ingest

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.TvgSourcePair
import com.dialbird.app.data.db.storedProgramsInWindow
import com.dialbird.app.sports.GuideSummaryCache
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class StalkerChannelImportTest {
    private val now = System.currentTimeMillis() / 1000L
    private val portal = PlaylistSourceEntity(
        id = "portal", name = "Portal", sourceType = SourceType.STALKER.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, includeSportsReplayVod = false,
    )
    private val other = PlaylistSourceEntity(
        id = "other", name = "Other", sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
    )
    private val otherFive = ChannelEntity(
        channelId = "other-five", sourceId = other.id, streamRef = "https://cdn.example.com/5.ts",
        tvgId = "5", tvgIdLower = "5", title = "Kids", visibility = "visible",
    )
    private val secrets = SourceSecrets(portalUrl = "https://portal.example.com/portal.php", portalMac = "00:1A:79:11:22:33")

    private var genres = """[{"id":"1","title":"General"}]"""
    private var channels = """[{"id":"5","name":"Alpha","cmd":"live:5","tv_genre_id":"1"}]"""
    private var guideTitle: String? = null
    private var xmltv = ""
    private var handshakes = 0
    private var token = ""
    private var refusal = "Authorization failed."
    private var guideDown = false

    private val okClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.url.encodedPath == "/guide.xml") xmltv else {
                    val action = req.url.queryParameter("action")
                    if (action != "handshake" && req.header("Authorization") != "Bearer $token") {
                        return@addInterceptor Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200)
                            .message("OK").body(refusal.toResponseBody("text/plain".toMediaType())).build()
                    }
                    if (guideDown && action == "get_epg_info") {
                        return@addInterceptor Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200)
                            .message("OK").body("".toResponseBody("text/plain".toMediaType())).build()
                    }
                    val js = when (action) {
                        "handshake" -> {
                            token = "fixture${++handshakes}"
                            """{"token":"$token"}"""
                        }
                        "get_profile" -> """{"id":"1","blocked":"0"}"""
                        "get_genres" -> genres
                        "get_categories" -> """[{"id":"9","title":"Films","censored":"0"}]"""
                        "get_all_channels" -> """{"data":$channels}"""
                        "get_epg_info" -> guideTitle?.let {
                            """{"data":{"5":[{"name":"$it","start_timestamp":"$now","stop_timestamp":"${now + 3_600}"}]}}"""
                        } ?: """{"data":{}}"""
                        "get_ordered_list" -> """{"data":[
                            {"id":"1","name":"Late film","cmd":"a","censored":1},
                            {"id":"2","name":"Family film","cmd":"b","censored":"0"}]}"""
                        else -> error("Unexpected portal action $action")
                    }
                    """{"js":$js}"""
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("text/plain".toMediaType())).build()
            }
            .build()

    private val client = IptvHttpClient(okClient)

    @BeforeTest
    fun clearSharedSessionsBefore() {
        StalkerPortal.clearSharedSessions()
    }

    @AfterTest
    fun tearDown() {
        StalkerPortal.clearSharedSessions()
        okClient.closeForTest()
    }

    private fun time(epochSec: Long): String =
        DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))

    private suspend fun titles(db: DialbirdDatabase): Map<String, List<String>> =
        GuideSummaryCache.resolveProgramsByChannel(
            channels = db.channelDao().getBySource(portal.id) + db.channelDao().getBySource(other.id),
            programs = db.storedProgramsInWindow(now - 1, now + 7_200),
            channelPrefs = emptyMap(),
            sourcesById = listOf(portal, other).associateBy { it.id },
        ).mapValues { (_, rows) -> rows.map { it.title } }

    @Test
    fun portalNumbersNeverBorrowOrLendAGuideAcrossSources() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            db.playlistSourceDao().upsert(other)
            db.channelDao().insertBatch(listOf(otherFive))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = other.id, tvgIdLower = "5", title = "Cartoons",
                        startEpochSec = now, endEpochSec = now + 3_600,
                    ),
                ),
            )
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = client)

            assertNull(repo.syncSingleSource(portal.id))
            val alpha = db.channelDao().getBySource(portal.id).single()
            assertEquals(mapOf(otherFive.channelId to listOf("Cartoons")), titles(db))
            val winners = GuideSummaryCache.resolveWinningSourceByChannel(
                channels = listOf(alpha), availableTvgSources = listOf(TvgSourcePair("5", other.id)),
                channelPrefs = emptyMap(), sourcesById = mapOf(portal.id to portal, other.id to other),
            )
            assertNull(winners[alpha.channelId])

            db.epgProgramDao().deleteBySource(other.id)
            guideTitle = "Portal show"
            assertNull(repo.syncSingleSource(portal.id))
            assertEquals(mapOf(alpha.channelId to listOf("Portal show")), titles(db))
            val stored = db.epgProgramDao().guideStamp(portal.id)
            val revisionBeforeUnchanged = SyncRepository.epgRevision.value
            repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(portal.id))
            assertEquals(stored, db.epgProgramDao().guideStamp(portal.id))
            assertEquals(0L, SyncRepository.epgRevision.value - revisionBeforeUnchanged)

            guideTitle = "Portal update"
            val revisionBeforeUpdate = SyncRepository.epgRevision.value
            assertEquals(1, repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(portal.id)).syncedSources)
            assertTrue(SyncRepository.epgRevision.value > revisionBeforeUpdate)
            assertEquals(mapOf(alpha.channelId to listOf("Portal update")), titles(db))

            // An XMLTV feed configured for this portal may still be keyed by its channel numbers.
            store.setSecrets(portal.id, store.getSecrets(portal.id).copy(epgUrl = "https://guide.example.com/guide.xml"))
            xmltv = "<tv><channel id=\"5\"><display-name>Station five</display-name></channel>" +
                "<programme channel=\"5\" start=\"${time(now)}\" stop=\"${time(now + 3_600)}\"><title>XMLTV show</title></programme></tv>"
            assertEquals(1, repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(portal.id)).syncedSources)
            assertEquals(listOf("XMLTV show"), titles(db)[alpha.channelId])
        } finally {
            db.close()
        }
    }

    @Test
    fun guideOnlyRefreshStillFeedsRowsImportedUnderTheirPortalNumber() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            db.channelDao().insertBatch(listOf(otherFive.copy(channelId = "legacy", sourceId = portal.id)))
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            guideTitle = "Portal show"
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = client)
            assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
            assertEquals(mapOf("legacy" to listOf("Portal show")), titles(db))
        } finally {
            db.close()
        }
    }

    @Test
    fun refreshesShareThePlaybackSessionAndSignInAgainOnlyWhenItExpires() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = client)
            StalkerPortal.acquireSharedSessionAsync(portal.id, secrets, StreamUrlResolver.DEFAULT_USER_AGENT, client)
            assertNull(repo.syncSingleSource(portal.id))
            assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
            assertEquals(1, handshakes)

            token = "replaced elsewhere"
            assertNull(repo.syncSingleSource(portal.id))
            assertEquals(2, handshakes)
        } finally {
            db.close()
        }
    }

    @Test
    fun aGuideRefreshThatFailsMakesTheNextOneSignInAgain() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = client)
            guideTitle = "Portal show"
            assertNull(repo.syncSingleSource(portal.id))
            assertEquals(1, handshakes)

            // This portal answers an expired session with an empty page.
            refusal = ""
            token = "replaced elsewhere"
            assertEquals(1, repo.syncEpgOnlyEnabledSources().failedSources)
            assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
            assertEquals(2, handshakes)

            guideDown = true
            assertEquals(1, repo.syncEpgOnlyEnabledSources().failedSources)
            guideDown = false
            assertEquals(1, repo.syncEpgOnlyEnabledSources().syncedSources)
            assertEquals(3, handshakes)
        } finally {
            db.close()
        }
    }

    @Test
    fun censoredChannelsAndGenresAreBlockedByParentalRules() = runBlocking {
        genres = """[{"id":"1","title":"General"},{"id":"2","title":"Late","censored":1}]"""
        channels = """[
            {"id":"1","name":"Number","cmd":"a","tv_genre_id":"1","censored":1},
            {"id":"2","name":"Text","cmd":"b","tv_genre_id":"1","censored":"1"},
            {"id":"3","name":"Zero","cmd":"c","tv_genre_id":"1","censored":"0"},
            {"id":"4","name":"Absent","cmd":"d","tv_genre_id":"1"},
            {"id":"5","name":"Genre","cmd":"e","tv_genre_id":"2","censored":0}
        ]"""
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            assertNull(SyncRepository(db = db, secretProvider = store, httpClient = client).syncSingleSource(portal.id))
            val rules = ParentRules(enabled = true, blockAdult = true)
            val allowed = db.channelDao().getBySource(portal.id).filter(rules::allows).mapTo(hashSetOf()) { it.title }
            assertEquals(hashSetOf("Zero", "Absent"), allowed)
        } finally {
            db.close()
        }
    }

    @Test
    fun censoredMoviesCarryTheAdultFlag() = runBlocking {
        val items = StalkerPortal(secrets, "agent", client).connectAsync()
            .vodItemsPageAsync(portal.id, categoryId = "9", categoryName = "Films").items
        assertEquals(mapOf("Late film" to true, "Family film" to false), items.associate { it.title to it.isAdult })
    }

    @Test
    fun aRenumberedPortalChannelKeepsItsFavorite() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(portal)
            val store = InMemorySecretStore().apply { setSecrets(portal.id, secrets) }
            val repo = SyncRepository(db = db, secretProvider = store, httpClient = client)
            assertNull(repo.syncSingleSource(portal.id))
            db.favoriteDao().upsert(FavoriteChannelEntity(db.channelDao().getBySource(portal.id).single().channelId))

            channels = """[{"id":"6","name":"Beta","cmd":"live:6","tv_genre_id":"1"},{"id":"7","name":"Alpha","cmd":"live:7","tv_genre_id":"1"}]"""
            assertNull(repo.syncSingleSource(portal.id))
            val alpha = db.channelDao().getBySource(portal.id).single { it.title == "Alpha" }
            assertEquals(listOf(alpha.channelId), db.favoriteDao().getAllIdsAcrossProfiles())
        } finally {
            db.close()
        }
    }
}
