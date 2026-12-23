package com.dialbird.app.data

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PortalAndRecordingPolicyTest {
    @Test fun registeredPortalResolvesLiveAndReplayGrantsAndOnlyRequestsSportsCategories() = runBlocking<Unit> {
        val identities = SourceSecrets(portalUrl = "https://portal.example/stalker_portal/c/",
            portalMac = "00:1A:79:00:01:02", portalUser = "fixture", portalPassword = "fixture-secret")
        var sessions = 0
        val catalogRequests = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("portal.example", req.url.host)
            assertFalse(req.url.toString().contains(identities.portalPassword))
            assertTrue(req.header("Cookie").orEmpty().contains(identities.portalMac))
            val form = req.body as? FormBody
            fun param(key: String) = req.url.queryParameter(key) ?: form?.let { body ->
                (0 until body.size).firstOrNull { body.name(it) == key }?.let(body::value)
            }
            val action = param("action")
            if (action != "handshake") assertEquals("Bearer session-$sessions", req.header("Authorization"))
            val missing = req.url.encodedPath.endsWith("portal.php")
            val json = if (missing) "" else when (action) {
                "handshake" -> { sessions++; """{"token":"session-$sessions"}""" }
                "do_auth" -> { assertEquals(identities.portalPassword, param("password")); """true""" }
                "get_profile" -> """{"id":"7","blocked":"0"}"""
                "get_genres" -> """[{"id":"1","title":"Sports"}]"""
                "get_all_channels" -> """{"data":[{"id":"24","name":"Match Live","cmd":"live:24","number":"7","xmltv_id":"Match.One","tv_genre_id":"1"}]}"""
                "get_epg_info" -> """{"data":{"24":[{"name":"Final","start_timestamp":"100","stop_timestamp":"200"}]}}"""
                "get_categories" -> """[{"id":"9","title":"NBA Replays"},{"id":"10","title":"Movies"},{"id":"11","title":"TV Series"}]"""
                "get_ordered_list" -> {
                    catalogRequests += param("category").orEmpty()
                    """{"total_items":4,"data":[{"id":"1","name":"Warriors vs Suns","cmd":"vod:1"},{"id":"2","name":"Episode 6","cmd":"vod:2"},
                        {"id":"3","name":"Finals","is_series":"1","cmd":"tv:1"},{"id":"4","name":"A Family Vacation","cmd":"vod:4"}]}"""
                }
                "create_link" -> {
                    val type = param("type")
                    assertEquals(if (type == "itv") "live:24" else "vod:1", param("cmd"))
                    """{"cmd":"ffmpeg https://media.example/$type/grant-$sessions.ts"}"""
                }
                else -> error("Unexpected portal request $action")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (missing) 404 else 200)
                .message("fixture").body("""{"js":$json}""".toResponseBody()).build()
        }.build()
        suspend fun connect() = StalkerPortal(identities, "Dialbird", http).connectAsync()
        val portal = connect()
        var live = ""
        portal.channelsAsync { channel, cmd -> assertEquals("Match.One", channel.tvgId); assertEquals("Sports", channel.rawGroup); live = cmd }
        portal.guideStreamingAsync("s", mapOf("24" to "Match.One")) { assertEquals("Final", it.single().title) }
            .also { assertEquals(1, it) }
        val replay = portal.sportsReplaysAsync("s") { "protected/$it" }.single()
        assertEquals(listOf("9"), catalogRequests)
        assertEquals("protected/vod:1", replay.streamRef)
        assertEquals("Warriors vs Suns", replay.title)
        val first = connect().tuneAsync(live)
        val second = connect().tuneAsync(live)
        assertNotEquals(first.url, second.url)
        assertTrue(second.headers.isEmpty())
        assertTrue(connect().tuneAsync(replay.streamRef.removePrefix("protected/"), replay = true).url.contains("/vod/"))
        assertTrue(runCatching { StalkerPortal.endpoints("http://portal.example/c/") }.isFailure)
        assertFalse(StalkerPortal.validMac("wrong"))
    }

    @Test fun replayTitlesNeedEventEvidenceAndEntertainmentIsExcluded() {
        assertTrue(SportsReplayFilter.isReplayItem("MLB Game Replays", "World Series Game 4"))
        assertTrue(SportsReplayFilter.isReplayItem("Sports Replays", "Madrid vs Barcelona"))
        assertFalse(SportsReplayFilter.isReplayItem("Movies", "World Series Game 4"))
        assertFalse(SportsReplayFilter.isReplayItem("NBA Replays", "The Last Dance"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports Replays", "NFL Finals S01E02"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports Replays", "World Cup S01.E02"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports Replays", "Final Destination"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports Replays", "Night at the Museum"))
        assertFalse(SportsReplayFilter.isReplayItem("Replay Archive", "Live concert"))
    }

    @Test fun fourStreamRecordingPreservesCurrentAudioAndRejectsAnExtraViewer() {
        val capacity = StreamCapacity()
        val quota = ProviderQuota("provider", 4)
        val paused = mutableListOf<Int>()
        var audible = 3
        repeat(4) { tile ->
            assertTrue(capacity.watch(tile, quota, isAudible = { audible == tile }) { paused += tile })
        }
        audible = 0
        assertTrue(capacity.record("scheduled", quota))
        assertEquals(listOf(1), paused)
        assertFalse(capacity.watch(1, quota) {})
        capacity.release("scheduled")
        assertTrue(capacity.watch(1, quota) {})
    }

    @Test fun scheduledRecordingCanReclaimAViewerButCannotDisplaceAnotherRecording() {
        val capacity = StreamCapacity()
        val one = ProviderQuota("provider", 1)
        var paused = false
        assertTrue(capacity.watch("TV", one) { paused = true })
        assertTrue(capacity.record("game", one))
        assertTrue(paused)
        assertFalse(capacity.record("second game", one))
        assertFalse(capacity.watch("TV", one) {})
        assertTrue(capacity.watch("other TV", ProviderQuota("other", 1)) {})
        capacity.release("game")
        assertTrue(capacity.watch("TV", one) {})
    }
}
