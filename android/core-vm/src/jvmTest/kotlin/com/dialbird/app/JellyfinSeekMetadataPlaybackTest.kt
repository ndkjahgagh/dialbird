package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Chapters and seek thumbnails arrive beside playback: they never hold it up and never land on another title. */
class JellyfinSeekMetadataPlaybackTest {
    private val server = "http://192.168.1.20:8096"

    private class MovieServer {
        val heldDetailRequests = AtomicInteger(0)
        val releaseFirstMovie = CountDownLatch(1)

        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val body = when {
                    path.endsWith("/PlaybackInfo") ->
                        """{"PlaySessionId":"sess-1","MediaSources":[{"Id":"ms1","Container":"mp4","SupportsDirectPlay":true,"MediaStreams":[]}]}"""
                    path.endsWith("/Users/u1/Items/movie-1") -> {
                        heldDetailRequests.incrementAndGet()
                        releaseFirstMovie.await(20, TimeUnit.SECONDS)
                        details("movie-1", "First film")
                    }
                    path.endsWith("/Users/u1/Items/movie-2") -> details("movie-2", "Second film")
                    else -> "{}"
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()

        private fun details(id: String, chapter: String) =
            """{"Id":"$id","Chapters":[{"StartPositionTicks":0,"Name":"$chapter"},{"StartPositionTicks":600000000,"Name":""}],
                "Trickplay":{"ms1":{"320":{"Width":320,"Height":180,"TileWidth":5,"TileHeight":5,"ThumbnailCount":100,"Interval":10000}}}}"""
    }

    private fun movie(id: String) =
        JellyfinItem(id = id, name = id, type = "Movie", officialRating = "G", libraryViewName = "Movies")

    private fun withMovieServer(block: suspend (DialbirdStore, StoreTestPlaybackEngine, MovieServer) -> Unit) {
        val movies = MovieServer()
        val secrets = InMemorySecretStore().apply {
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true, serverUrl = server, serverName = "Den", userId = "u1",
                    username = "sam", accessToken = "tok", deviceId = "dev-1",
                ),
            )
        }
        try {
            runIsolatedStoreTest(secrets = secrets, httpClient = IptvHttpClient(movies.http)) { store, _, engine, _, _, _ ->
                store.uiStateHolder.update {
                    it.copy(
                        modulesConfigured = true,
                        enabledModules = EnabledAppModules(iptvLive = false, jellyfin = true),
                        jellyfin = JellyfinUiState(enabled = true, isConfigured = true, serverUrl = server, serverName = "Den"),
                    )
                }
                block(store, engine, movies)
            }
        } finally {
            movies.releaseFirstMovie.countDown()
            movies.http.dispatcher.executorService.shutdownNow()
        }
    }

    private suspend fun startFirstMovieWithDetailsPending(store: DialbirdStore, engine: StoreTestPlaybackEngine, movies: MovieServer) {
        store.openJellyfinPlayback(movie("movie-1"))
        assertTrue(awaitCondition(10_000L) { engine.openCalls.isNotEmpty() }, "the video opens while its details are pending")
        assertTrue(awaitCondition(5_000L) { movies.heldDetailRequests.get() >= 1 })
        assertTrue(store.uiState.value.singlePlayer.jellyfinChapters.isEmpty())
        assertNull(store.uiState.value.singlePlayer.jellyfinTrickplay)
    }

    @Test
    fun chaptersAndThumbnailsAppearAfterPlaybackOpensAndClearOnClose() = withMovieServer { store, engine, movies ->
        startFirstMovieWithDetailsPending(store, engine, movies)

        movies.releaseFirstMovie.countDown()

        assertTrue(awaitCondition(5_000L) { store.uiState.value.singlePlayer.jellyfinChapters.isNotEmpty() })
        val player = store.uiState.value.singlePlayer
        assertEquals(listOf("First film" to 0L, "" to 60_000L), player.jellyfinChapters.map { it.name to it.startMs })
        assertEquals(listOf(0, 1), player.jellyfinChapters.map { it.index })
        assertEquals("movie-1", player.jellyfinTrickplay?.itemId)
        assertEquals(1, engine.openCalls.size)

        val tile = assertNotNull(store.jellyfin.buildActiveTrickplayTileSpec(260_000L))
        assertEquals("$server/Videos/movie-1/Trickplay/320/1.jpg?mediaSourceId=ms1", tile.imageUrl)
        assertTrue(tile.authHeaderValue.contains("tok"))

        store.closeSinglePlayer()
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.jellyfinChapters.isEmpty() })
        assertNull(store.uiState.value.singlePlayer.jellyfinTrickplay)
    }

    @Test
    fun theTokenIsNotOfferedToAnotherServerOrItem() = withMovieServer { store, engine, movies ->
        startFirstMovieWithDetailsPending(store, engine, movies)
        movies.releaseFirstMovie.countDown()
        assertTrue(awaitCondition(5_000L) { store.uiState.value.singlePlayer.jellyfinTrickplay != null })

        store.uiStateHolder.update { it.copy(jellyfin = it.jellyfin.copy(serverUrl = "http://192.168.1.99:8096")) }
        assertNull(store.jellyfin.buildActiveTrickplayTileSpec(0L))

        store.uiStateHolder.update {
            it.copy(
                jellyfin = it.jellyfin.copy(serverUrl = server),
                singlePlayer = it.singlePlayer.copy(jellyfinTrickplay = it.singlePlayer.jellyfinTrickplay?.copy(itemId = "movie-9")),
            )
        }
        assertNull(store.jellyfin.buildActiveTrickplayTileSpec(0L))
    }

    @Test
    fun lateDetailsOfThePreviousTitleAreDropped() = withMovieServer { store, engine, movies ->
        startFirstMovieWithDetailsPending(store, engine, movies)
        store.openJellyfinPlayback(movie("movie-2"))
        assertTrue(awaitCondition(10_000L) { store.uiState.value.singlePlayer.jellyfinTrickplay?.itemId == "movie-2" })

        movies.releaseFirstMovie.countDown()
        delay(300L)

        assertEquals("movie-2", store.uiState.value.singlePlayer.jellyfinTrickplay?.itemId)
        assertEquals("Second film", store.uiState.value.singlePlayer.jellyfinChapters.first().name)
    }
}
