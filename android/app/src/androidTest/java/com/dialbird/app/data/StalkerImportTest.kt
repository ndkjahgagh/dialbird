package com.dialbird.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StalkerImportTest {
    @Test fun portalPublishesGuideAndSealedSportsCatalogAndPreservesItOnAnIncompleteRefresh() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, DialbirdDatabase::class.java).build()
        val secrets = InMemorySecretStore()
        val id = "portal"
        val now = System.currentTimeMillis() / 1000
        var breakReplays = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val action = req.url.queryParameter("action")
            val body = when (action) {
                "handshake" -> """{"token":"fixture"}"""
                "get_profile" -> """{"id":1}"""
                "get_genres" -> """[{"id":"g","title":"Sports"}]"""
                "get_all_channels" -> """{"data":[{"id":"99","cmd":"provider-command","name":"ESPN","tv_genre_id":"g","xmltv_id":"station"}]}"""
                "get_epg_info" -> """{"data":{"99":[{"name":"Final game","start_timestamp":$now,"stop_timestamp":${now+300}}]}}"""
                "get_categories" -> """[{"id":"s","title":"NFL Replays"},{"id":"m","title":"Movies"}]"""
                "get_ordered_list" -> {
                    assertEquals("s", req.url.queryParameter("category"))
                    """{"total_items":2,"data":[{"id":"7","name":"Vikings vs Bears","cmd":"private-replay-command"},{"id":"8","name":"Watch a Movie","cmd":"movie"}]}"""
                }
                else -> error("Unexpected request $action")
            }
            val code = if (breakReplays && action == "get_ordered_list") 503 else 200
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                .body("""{"js":$body}""".toResponseBody()).build()
        }.build()
        try {
            val source = PlaylistSourceEntity(id, "Test portal", "STALKER", "CURATED_PASSTHROUGH", 0, includeSportsReplayVod = true)
            db.playlistSourceDao().upsert(source)
            secrets.setSecrets(id, SourceSecrets(portalUrl="https://fixture.example/c/", portalMac="00:1A:79:00:00:01"))
            val sync = SyncRepository(db, secrets, IptvHttpClient(http))
            assertNull(sync.syncSingleSource(id))
            val channel = db.channelDao().getAllEnabledChannels().single()
            assertTrue(channel.streamRef.startsWith(StreamFieldCipher.PREFIX))
            assertEquals("provider-command", StreamFieldCipher.open(channel.streamRef, secrets.getSecrets(id)))
            val saved = db.sportsReplayDao().observeAll().first().single()
            assertEquals("Vikings vs Bears", saved.title)
            assertEquals("private-replay-command", StreamFieldCipher.open(saved.streamRef, secrets.getSecrets(id)))
            assertEquals("Final game", db.epgProgramDao().getProgramsForTvgsInWindow(listOf(channel.tvgIdLower), now-1, now+360).single().title)
            breakReplays = true
            assertNotNull(sync.syncSingleSource(id))
            assertEquals(channel.channelId, db.channelDao().getAllEnabledChannels().single().channelId)
            assertEquals(saved, db.sportsReplayDao().observeAll().first().single())
            db.playlistSourceDao().upsert(source.copy(includeSportsReplayVod = false))
            assertNull(sync.syncSingleSource(id))
            assertEquals(0, db.sportsReplayDao().countEnabledReplays())
        } finally { db.close() }
    }
}
