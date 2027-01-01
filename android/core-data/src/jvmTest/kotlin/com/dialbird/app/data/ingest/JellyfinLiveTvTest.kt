package com.dialbird.app.data.ingest

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.storedProgramsInWindow
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.LiveCapture
import java.io.IOException
import java.net.InetAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

class JellyfinLiveTvTest {
    private class Call(val method: String, val path: String, val query: String, val token: String, val body: String)

    private val config = JellyfinConfig(
        enabled = true, serverUrl = "https://media.example.com", serverName = "Home", userId = "user",
        username = "viewer", accessToken = "token-a", deviceId = "device",
    )
    private val source = PlaylistSourceEntity(
        id = SourceType.JELLYFIN_LIVE_SOURCE_ID, name = "Home TV", sourceType = SourceType.JELLYFIN_LIVE.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, priority = 100, includeSportsReplayVod = false,
    )
    private val calls = CopyOnWriteArrayList<Call>()
    private var channels = rows("""{"Id":"a1","Name":"One","ChannelNumber":"4.1","ChannelType":"TV","ImageTags":{"Primary":"tag"}}""")
    private var programs = rows()
    private var playbackInfo = "{}"
    private var status = 200
    private var offline = false

    private val okClient = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.42"))
        })
        .addInterceptor { chain ->
            val req = chain.request()
            val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            calls += Call(req.method, req.url.encodedPath, req.url.query.orEmpty(), req.header("Authorization").orEmpty(), body)
            if (offline) throw IOException("offline")
            val reply = when {
                req.url.encodedPath == "/LiveTv/Channels" -> page(channels, req.url.queryParameter("startIndex")!!.toInt())
                req.url.encodedPath == "/LiveTv/Programs" -> programs
                req.url.encodedPath.endsWith("/PlaybackInfo") -> playbackInfo
                else -> ""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("Reply")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }
        .build()
    private val http = IptvHttpClient(okClient)
    private val client = JellyfinClient(http)
    private var pageSize = Int.MAX_VALUE
    private var stopAt: Int? = null

    private fun rows(vararg row: String) = """{"Items":[${row.joinToString()}],"TotalRecordCount":${row.size}}"""

    /** Serves [pageSize] rows of a list from [start], as a server with a lower page limit than asked for does. */
    private fun page(list: String, start: Int): String {
        val root = runCatching { Json.parseToJsonElement(list).jsonObject }.getOrNull() ?: return list
        val items = root["Items"]?.jsonArray ?: return list
        if (start == stopAt) return """{"Items":[],"TotalRecordCount":${items.size}}"""
        return """{"Items":[${items.drop(start).take(pageSize).joinToString()}],"TotalRecordCount":${items.size}}"""
    }

    private fun repo(db: DialbirdDatabase, config: JellyfinConfig? = this.config) = SyncRepository(
        db = db,
        secretProvider = InMemorySecretStore().apply { config?.let(::setJellyfinConfig) },
        httpClient = http,
    )

    private fun withDb(block: suspend (DialbirdDatabase) -> Unit) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(source)
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun guide(db: DialbirdDatabase): List<EpgProgramEntity> {
        val now = System.currentTimeMillis() / 1000L
        return db.storedProgramsInWindow(now - 60, now + 7_200)
    }

    @AfterTest
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        okClient.closeForTest()
    }

    @Test
    fun channelsAndGuideAreImportedAndNoTunerIsOpened() = withDb { db ->
        pageSize = 1
        channels = rows(
            """{"Id":"a1","Name":"One","ChannelNumber":"4.1","ChannelType":"TV","ImageTags":{"Primary":"tag"}}""",
            """{"Id":"b2","Name":"Two","Number":"7","ChannelType":"Radio"}""",
            """{"Id":"","Name":"Broken"}""",
        )
        val start = Instant.ofEpochSecond(System.currentTimeMillis() / 1000L)
        programs = rows(
            """{"ChannelId":"A1","Name":"Match","EpisodeTitle":"Final","Overview":"Text","StartDate":"$start",
                "EndDate":"${start.plusSeconds(3_600)}","OfficialRating":"TV-14","IsSports":true,"IsLive":true}""",
            """{"ChannelId":"a1","Name":"Backwards","StartDate":"$start","EndDate":"$start"}""",
            """{"ChannelId":"a1","Name":"Undated"}""",
        )
        assertNull(repo(db).syncSingleSource(source.id))

        val saved = db.channelDao().getBySource(source.id).sortedBy { it.sortOrder }
        assertEquals(listOf("One", "Two"), saved.map { it.title })
        assertEquals(listOf("jellyfin:a1", "jellyfin:b2"), saved.map { it.streamRef })
        assertEquals(listOf<Int?>(4, 7), saved.map { it.channelNumber })
        assertTrue(saved[0].logoUrl.startsWith("https://media.example.com/Items/a1/Images/Primary"), saved[0].logoUrl)
        assertFalse("token-a" in saved[0].logoUrl)
        val programme = guide(db).single()
        assertEquals(saved[0].tvgIdLower, programme.tvgIdLower)
        assertEquals(listOf("Match", "Final", "Text", "TV-14"), programme.run { listOf(title, subtitle, description, contentRating) })
        assertEquals(start.epochSecond to start.epochSecond + 3_600, programme.startEpochSec to programme.endEpochSec)
        assertTrue(programme.isLive)
        assertEquals(setOf("/LiveTv/Channels", "/LiveTv/Programs"), calls.map { it.path }.toSet())
    }

    @Test
    fun logosOfAServerAtHomeAreAllowedUntilTheAccountSignsOut() = withDb { db ->
        assertNull(repo(db, config.copy(serverUrl = "http://192.168.1.20:8096")).syncSingleSource(source.id))
        val logo = db.channelDao().getBySource(source.id).single().logoUrl
        assertTrue(logo.startsWith("http://192.168.1.20:8096/Items/a1/Images/Primary"), logo)
        assertTrue(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl(logo))
        assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl(logo.replace(":8096", ":8097")))

        StreamUrlResolver.refreshConfiguredSecrets(InMemorySecretStore())
        assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl(logo))
    }

    @Test
    fun theGuideIsAskedForInSmallGroupsOfChannels() = runBlocking {
        client.fetchLiveProgramsAsync(config, (1..60).map { "c$it" }, 1_000L, 2_000L, "staging") {}
        val asked = calls.map { call ->
            Json.parseToJsonElement(call.body).jsonObject.also {
                assertEquals("1970-01-01T00:16:40Z", it["MinEndDate"]!!.jsonPrimitive.content)
                assertEquals("1970-01-01T00:33:20Z", it["MaxStartDate"]!!.jsonPrimitive.content)
            }["ChannelIds"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(listOf(25, 25, 10), asked.map { it.size })
        assertEquals((1..60).map { "c$it" }, asked.flatten())
    }

    @Test
    fun aGuideOnlyRefreshReadsJellyfinAndKeepsTheOldGuideWhenItFails() = withDb { db ->
        val repo = repo(db)
        assertNull(repo.syncSingleSource(source.id))
        val start = Instant.ofEpochSecond(System.currentTimeMillis() / 1000L)
        programs = rows("""{"ChannelId":"a1","Name":"News","StartDate":"$start","EndDate":"${start.plusSeconds(600)}"}""")
        assertEquals(1, repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(source.id)).syncedSources)
        assertEquals(listOf("News"), guide(db).map { it.title })
        val goodSync = db.playlistSourceDao().getById(source.id)?.lastSyncEpochSec
        programs = rows()
        assertEquals(1, repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(source.id)).failedSources)
        assertEquals(goodSync, db.playlistSourceDao().getById(source.id)?.lastSyncEpochSec)
        assertEquals(listOf("News"), guide(db).map { it.title })
        programs = "<html>"
        assertEquals(1, repo.syncEpgOnlyEnabledSources(onlySourceIds = setOf(source.id)).failedSources)
        assertEquals(listOf("News"), guide(db).map { it.title })
    }

    @Test
    fun aChannelWithANewIdKeepsItsFavorite() = withDb { db ->
        val repo = repo(db)
        assertNull(repo.syncSingleSource(source.id))
        db.favoriteDao().upsert(FavoriteChannelEntity(db.channelDao().getBySource(source.id).single().channelId))
        channels = rows(
            """{"Id":"z8","Name":"Two","ChannelNumber":"4.1","ChannelType":"TV"}""",
            """{"Id":"z9","Name":"One","ChannelNumber":"4.2","ChannelType":"TV"}""",
        )
        assertNull(repo.syncSingleSource(source.id))
        val one = db.channelDao().getBySource(source.id).single { it.title == "One" }
        assertEquals("jellyfin:z9", one.streamRef)
        assertEquals(listOf(one.channelId), db.favoriteDao().getAllIdsAcrossProfiles())
    }

    @Test
    fun incompleteLivePaginationPreservesTheLastCompleteLineup() = withDb { db ->
        channels = rows(*(1..800).map { "{\"Id\":\"c$it\",\"Name\":\"Station $it\"}" }.toTypedArray())
        pageSize = 500
        val sync = repo(db)
        assertNull(sync.syncSingleSource(source.id))
        val before = db.channelDao().getBySource(source.id)
        assertEquals(800, before.size)

        stopAt = 500
        assertNotNull(sync.syncSingleSource(source.id))
        assertEquals(before.size, db.channelDao().getBySource(source.id).size)
        stopAt = null
        assertNull(sync.syncSingleSource(source.id))
        assertEquals(800, db.channelDao().getBySource(source.id).size)
    }

    @Test
    fun malformedOrRepeatedChannelRowsCannotReplaceThePreviousLineup() = withDb { db ->
        val sync = repo(db)
        assertNull(sync.syncSingleSource(source.id))
        val before = db.channelDao().getBySource(source.id)
        val good = """{"Id":"b","Name":"Other"}"""
        pageSize = 1
        for (bad in listOf("null", "{}", good)) {
            channels = rows(good, bad)
            assertNotNull(sync.syncSingleSource(source.id))
            assertEquals(before, db.channelDao().getBySource(source.id))
        }
    }

    @Test
    fun aReplyWithoutChannelsOrASignedOutAccountKeepsTheSavedChannels() = withDb { db ->
        assertNull(repo(db).syncSingleSource(source.id))
        for (reply in listOf(rows(), "{}", "<html>")) {
            channels = reply
            val err = repo(db).syncSingleSource(source.id)
            assertNotNull(err, "Expected non-null error for invalid/empty Jellyfin reply: $reply")
            assertEquals(1, db.channelDao().getBySource(source.id).size, reply)
        }
        val signIn = "Sign in to Jellyfin with a user who can watch live TV."
        calls.clear()
        assertEquals(signIn, repo(db, config = null).syncSingleSource(source.id))
        assertEquals(emptyList(), calls)
        for (code in listOf(401, 403)) {
            status = code
            assertEquals(signIn, repo(db).syncSingleSource(source.id))
        }
        assertEquals(1, db.channelDao().getBySource(source.id).size)
    }

    private suspend fun open(config: JellyfinConfig = this.config, opened: MutableList<String> = mutableListOf()) =
        client.fetchPlaybackPlanAsync(config = config, itemId = "a1", onLiveStreamOpened = { opened += it })

    private fun mediaSource(extra: String) =
        """{"PlaySessionId":"session","MediaSources":[{"Id":"ms","Container":"ts","LiveStreamId":"live/1",$extra
            "MediaStreams":[{"Type":"Video","Index":0,"Codec":"h264"},{"Type":"Audio","Index":1,"Codec":"aac"}]}]}"""

    @Test
    fun theSelectedTunerAndAdditionalOpenedTunersAreTrackedOnce() = runBlocking {
        playbackInfo = mediaSource(""""SupportsDirectPlay":true,""").replace(
            """"MediaSources":[""",
            """"MediaSources":[{"Id":"a","LiveStreamId":"other","SupportsDirectPlay":false,"SupportsDirectStream":false},""",
        )
        val opened = mutableListOf<String>()
        val plan = open(opened = opened)
        assertEquals(listOf("other", "live/1"), opened)
        assertTrue("liveStreamId=live%2F1" in plan.effectiveStreamUrl())
    }

    @Test
    fun openingAsksForATunerAndUsesItsIdInTheAddress() = runBlocking {
        playbackInfo = mediaSource(""""SupportsDirectPlay":true,"SupportsDirectStream":true,"SupportsTranscoding":true,""")
        val opened = mutableListOf<String>()
        val plan = open(opened = opened)
        assertEquals(listOf("live/1"), opened)
        assertEquals("true", (Json.parseToJsonElement(calls.single().body) as JsonObject)["AutoOpenLiveStream"]!!.jsonPrimitive.content)
        assertTrue("liveStreamId=live%2F1" in plan.effectiveStreamUrl(), plan.effectiveStreamUrl())

        // A film is asked for as before.
        calls.clear()
        client.fetchPlaybackPlanAsync(config = config, itemId = "film")
        assertFalse("AutoOpenLiveStream" in calls.single().body)
    }

    @Test
    fun aReplyThatCannotBePlayedStillReportsTheTunerItOpened() = runBlocking {
        playbackInfo = mediaSource(""""SupportsDirectPlay":false,"SupportsDirectStream":false,"SupportsTranscoding":false,""")
        val opened = mutableListOf<String>()
        assertFailsWith<Exception> { open(opened = opened) }
        assertEquals(listOf("live/1"), opened)
        assertEquals(1, calls.size)
    }

    @Test
    fun aQualityLimitOpensOneTunerAndConverts() = runBlocking {
        playbackInfo = mediaSource(
            """"Bitrate":0,"SupportsDirectPlay":true,"SupportsDirectStream":true,"SupportsTranscoding":true,
                "TranscodingUrl":"/videos/a1/master.m3u8?LiveStreamId=live%2F1",""",
        )
        val opened = mutableListOf<String>()
        val plan = open(config.copy(maxStreamingBitrateBps = 4_000_000), opened)
        assertEquals(JellyfinPlayMethod.TRANSCODE, plan.playMethod)
        assertEquals(listOf("live/1"), opened)
        assertEquals(1, calls.size)
    }

    @Test
    fun closingReportsWhetherTheServerAnswered() = runBlocking {
        assertTrue(client.closeLiveStreamAsync(config, "live/1"))
        val call = calls.single()
        assertEquals(listOf("POST", "/LiveStreams/Close", "liveStreamId=live/1"), listOf(call.method, call.path, call.query))
        assertTrue("token-a" in call.token)
        status = 404
        assertTrue(client.closeLiveStreamAsync(config, "live/1"))
        for (error in listOf(401, 403, 408, 429, 503)) {
            status = error
            assertFalse(client.closeLiveStreamAsync(config, "live/1"))
        }
        offline = true
        assertFalse(client.closeLiveStreamAsync(config, "live/1"))
    }

    private val tunerChannel = ChannelEntity(
        channelId = "tuner", sourceId = source.id, streamRef = "jellyfin:a1", tvgIdLower = "jellyfin.a1", title = "One",
    )

    @Test
    fun onlyTheJellyfinSourceHasTunerAddressesAndTheyAreNotWebAddresses() {
        val url = StreamUrlResolver.resolveLivePlayback(tunerChannel, source, SourceSecrets(), "agent").url
        assertEquals("jellyfin:a1", url)
        assertFalse(StreamUrlResolver.isSafeHttpUrl(url))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport(url))
        val secrets = SourceSecrets(playlistUrl = "https://cdn.example.com/list.m3u")
        val playlist = "#EXTM3U\n#EXTINF:-1,One\njellyfin:a1\n#EXTINF:-1,Two\nhttps://cdn.example.com/2.ts\n"
        val parsed = M3uStreamParser.parse(playlist, StreamUrlResolver.buildRedactionContext("list", secrets))
        assertEquals(listOf("Two"), parsed.candidates.map { it.title })
        assertEquals("", StreamUrlResolver.resolveLivePlayback(tunerChannel.copy(streamRef = "https://cdn.example.com/1.ts"), source, secrets, "agent").url)
    }

    @Test
    fun recordingsNeverChooseATuner() {
        val other = source.copy(id = "other", sourceType = SourceType.M3U_PLAYLIST.name, priority = 0)
        val otherChannel = tunerChannel.copy(channelId = "other-one", sourceId = other.id, streamRef = "https://cdn.example.com/1.ts")
        val rule = AutoDvrRuleEntity(id = "r", label = "News", ruleType = "keyword", matchQuery = "News")
        fun planned(channel: ChannelEntity) = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            listOf(rule),
            listOf(EpgProgramEntity(sourceId = channel.sourceId, tvgIdLower = channel.tvgIdLower, title = "News", startEpochSec = 100L, endEpochSec = 1_200L)),
            listOf(channel), emptyList(), 0L,
        ).candidates.size
        assertEquals(1, planned(otherChannel))
        assertEquals(0, planned(tunerChannel))

        val targets = LiveCapture.buildOrderedDvrFailoverTargets(
            primaryChannel = otherChannel.copy(channelId = "primary"), primarySource = other, primarySecrets = SourceSecrets(),
            peers = listOf(tunerChannel to source, otherChannel to other), secretsForSource = { SourceSecrets() },
        )
        assertEquals(listOf("other-one"), targets.map { it.channel.channelId })
    }
}
