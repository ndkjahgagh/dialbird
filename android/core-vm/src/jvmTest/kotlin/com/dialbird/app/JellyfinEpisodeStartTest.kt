package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.vm.core.CastBridge
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** An episode started without a queue plays at once; its season list only feeds Up Next and the episode picker. */
class JellyfinEpisodeStartTest {
    private val server = "http://192.168.1.20:8096"
    private val firstEpisode = JellyfinItem(
        id = "ep-1",
        name = "Opener",
        type = "Episode",
        officialRating = "TV-G",
        seriesId = "show-1",
        seasonId = "season-1",
        seriesName = "Example Show",
        seasonNumber = 1,
        episodeNumber = 1,
        libraryViewName = "Shows",
    )

    private class SeasonServer(converting: Boolean = false) {
        val released = CopyOnWriteArrayList<String>()
        private val source = if (converting) {
            """"SupportsDirectPlay":false,"SupportsTranscoding":true,"TranscodingUrl":"/videos/ep-1/master.m3u8?PlaySessionId=sess-1","""
        } else {
            """"SupportsDirectPlay":true,"""
        }
        val seasonRequests = AtomicInteger(0)
        val planRequests = AtomicInteger(0)
        val releaseSeason = CountDownLatch(1)

        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val body = when {
                    path.endsWith("/Episodes") -> {
                        seasonRequests.incrementAndGet()
                        releaseSeason.await(20, TimeUnit.SECONDS)
                        """{"Items":[
                            {"Id":"ep-1","Name":"Opener","Type":"Episode","SeriesId":"show-1","ParentIndexNumber":1,"IndexNumber":1,"OfficialRating":"TV-G"},
                            {"Id":"ep-2","Name":"Mature","Type":"Episode","SeriesId":"show-1","ParentIndexNumber":1,"IndexNumber":2,"OfficialRating":"TV-MA"},
                            {"Id":"ep-3","Name":"Encore","Type":"Episode","SeriesId":"show-1","ParentIndexNumber":1,"IndexNumber":3,"OfficialRating":"TV-PG"}
                        ]}"""
                    }
                    path.endsWith("/PlaybackInfo") -> {
                        planRequests.incrementAndGet()
                        """{"PlaySessionId":"sess-1","MediaSources":[{"Id":"ms1","Container":"mp4",$source"MediaStreams":[]}]}"""
                    }
                    path.endsWith("/ActiveEncodings") -> {
                        released += chain.request().url.queryParameter("playSessionId").orEmpty()
                        ""
                    }
                    else -> "{}"
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()
    }

    private fun withSeasonServer(
        castBridge: CastBridge = CastBridge.NoOp,
        converting: Boolean = false,
        block: suspend (DialbirdStore, StoreTestPlaybackEngine, SeasonServer) -> Unit,
    ) {
        val season = SeasonServer(converting)
        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = server,
                    serverName = "Den",
                    userId = "u1",
                    username = "sam",
                    accessToken = "tok",
                    deviceId = "dev-1",
                ),
            )
        }
        try {
            runIsolatedStoreTest(
                secrets = secrets,
                httpClient = IptvHttpClient(season.http),
                castBridgeFactory = { castBridge },
            ) { store, _, engine, _, _, _ ->
                store.uiStateHolder.update {
                    it.copy(
                        modulesConfigured = true,
                        enabledModules = EnabledAppModules(iptvLive = false, jellyfin = true),
                        jellyfin = JellyfinUiState(enabled = true, isConfigured = true, serverUrl = server, serverName = "Den"),
                    )
                }
                block(store, engine, season)
            }
        } finally {
            season.releaseSeason.countDown()
            season.http.dispatcher.executorService.shutdownNow()
        }
    }

    private suspend fun startWithSeasonPending(store: DialbirdStore, engine: StoreTestPlaybackEngine, season: SeasonServer) {
        store.openJellyfinPlayback(firstEpisode)
        assertTrue(awaitCondition(10_000L) { engine.openCalls.isNotEmpty() }, "the video opens while the season list is pending")
        assertTrue(awaitCondition(5_000L) { season.seasonRequests.get() == 1 })
        assertFalse(store.uiState.value.singlePlayer.hasNextEpisode)
    }

    @Test
    fun episodeOpensBeforeTheSeasonListAndGetsItsQueueAfterwards() = withSeasonServer { store, engine, season ->
        startWithSeasonPending(store, engine, season)
        val playing = store.activeTarget

        season.releaseSeason.countDown()

        assertTrue(awaitCondition(5_000L) { store.uiState.value.singlePlayer.hasNextEpisode }, "the late list fills Up Next")
        assertEquals("Mature", store.uiState.value.singlePlayer.nextEpisodeTitle)
        assertEquals("ep-1", store.uiState.value.singlePlayer.activeEpisodeId)
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), store.getAdjacentSeriesEpisodes().map { it.episodeId })
        assertSame(playing, store.activeTarget, "recovery and Cast compare the active target by identity")
        assertEquals("ep-2", (playing as ActivePlaybackTarget.JellyfinItemTarget).nextEpisode?.id)
        assertEquals(1, season.seasonRequests.get())
        assertEquals(1, season.planRequests.get())
        assertEquals(1, engine.openCalls.size)
    }

    @Test
    fun lateSeasonListIsFilteredByTheRulesInForceWhenItLands() = withSeasonServer { store, engine, season ->
        startWithSeasonPending(store, engine, season)
        store.uiStateHolder.update {
            it.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG", lockReplays = false))
        }

        season.releaseSeason.countDown()

        assertTrue(awaitCondition(5_000L) { store.uiState.value.singlePlayer.hasNextEpisode })
        assertEquals("Encore", store.uiState.value.singlePlayer.nextEpisodeTitle)
        assertEquals(listOf("ep-1", "ep-3"), store.uiState.value.singlePlayer.adjacentEpisodes.map { it.episodeId })
    }

    @Test
    fun lateSeasonListIsIgnoredOnceAnotherItemPlays() = withSeasonServer { store, engine, season ->
        startWithSeasonPending(store, engine, season)
        store.openJellyfinPlayback(JellyfinItem(id = "movie-1", name = "Film", type = "Movie", officialRating = "PG", libraryViewName = "Movies"))
        assertTrue(awaitCondition(5_000L) { engine.openCalls.size == 2 })

        season.releaseSeason.countDown()
        delay(300L)

        val target = store.activeTarget as ActivePlaybackTarget.JellyfinItemTarget
        assertEquals("movie-1", target.item.id)
        assertTrue(target.episodeQueue.isEmpty())
        assertNull(target.nextEpisode)
        assertFalse(store.uiState.value.singlePlayer.hasNextEpisode)
        assertTrue(store.uiState.value.singlePlayer.adjacentEpisodes.isEmpty())
    }

    @Test
    fun aConversionIsReleasedWhenItsStartIsCancelled() = withSeasonServer(converting = true) { store, engine, season ->
        // Cast waits for the season list, so the plan is ready but not opened yet.
        store.uiStateHolder.update { it.copy(cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTING)) }
        store.openJellyfinPlayback(firstEpisode)
        assertTrue(awaitCondition(5_000L) { season.planRequests.get() == 1 && season.seasonRequests.get() == 1 })
        delay(300L)
        assertTrue(season.released.isEmpty())

        store.jellyfin.cancelPendingJellyfinPlaybackPlan()

        assertTrue(awaitCondition(5_000L) { season.released.isNotEmpty() })
        assertEquals(listOf("sess-1"), season.released.toList())
        assertTrue(engine.openCalls.isEmpty())
    }

    @Test
    fun castTargetCarriesTheSeasonList() {
        val bridge = object : CastBridge by CastBridge.NoOp {
            override var pendingCastTarget: ActivePlaybackTarget? = null
        }
        withSeasonServer(castBridge = bridge) { store, engine, season ->
            store.uiStateHolder.update { it.copy(cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTING)) }
            store.openJellyfinPlayback(firstEpisode)
            assertTrue(awaitCondition(5_000L) { season.planRequests.get() == 1 && season.seasonRequests.get() == 1 })
            delay(200L)
            assertNull(bridge.pendingCastTarget)

            season.releaseSeason.countDown()

            assertTrue(awaitCondition(5_000L) { bridge.pendingCastTarget != null })
            val target = bridge.pendingCastTarget as ActivePlaybackTarget.JellyfinItemTarget
            assertEquals("ep-2", target.nextEpisode?.id)
            assertEquals(3, target.episodeQueue.size)
            assertTrue(engine.openCalls.isEmpty())
        }
    }
}
