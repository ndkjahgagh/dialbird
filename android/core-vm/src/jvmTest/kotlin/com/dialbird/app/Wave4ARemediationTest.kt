package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Wave4ARemediationTest {

    private class FakeSlot0Handle : PlayerSlotHandle {
        val stopCalls = AtomicInteger(0)
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun stop() { stopCalls.incrementAndGet() }
        override fun stop(clearItems: Boolean) { stopCalls.incrementAndGet() }
        override fun setVolume(volume: Float) = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = error("unused")
        override fun currentPositionMs(): Long = 45_000L
        override fun durationMs(): Long = 3_600_000L
    }

    private class FakeSlot0Engine : PlaybackEngine {
        val slot0 = FakeSlot0Handle()
        private val _slots = MutableStateFlow(
            mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    status = SlotPlaybackStatus.READY,
                    playWhenReady = true,
                    isPlaying = true,
                ),
            ),
        )
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = slot0
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    private fun jsonResponse(req: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun h40_pictureInPictureSurvivesBackgroundForVodAndStopsWhenPipCloses() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave4a-h40-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-h40-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean("bg_audio_enabled", false)
            }
        }
        val engine = FakeSlot0Engine()
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = engine,
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                store.activeTarget = ActivePlaybackTarget.IptvVodItem(
                    item = VodCatalogItem(
                        id = "vod-1",
                        sourceId = "src-1",
                        kind = VodKind.MOVIE,
                        title = "Sample Movie",
                        categoryId = "cat-1",
                        categoryName = "Movies",
                        streamRef = "https://example.invalid/movie.m3u8",
                    ),
                )
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        isTvDevice = false,
                        bgAudioEnabled = false,
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = true,
                            isLiveStream = false,
                            isPaused = false,
                        ),
                    )
                }
                // Backgrounding with keepPictureInPicture = true must NOT stop slot 0 even for VOD with bgAudioEnabled = false.
                store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
                assertEquals("PiP active on VOD must keep slot 0 alive on background", 0, engine.slot0.stopCalls.get())

                // Closing PiP while still backgrounded must suspend slot 0.
                store.onPictureInPictureStoppedWhileBackgrounded()
                assertEquals("Closing PiP while backgrounded must stop slot 0", 1, engine.slot0.stopCalls.get())
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    private class PlexRoutes(val store: DialbirdStore, val db: DialbirdDatabase, val lanCalls: List<String>, val wanCalls: List<String>)

    /** A Plex server with a LAN and a WAN address. [lan] may fail or delay a LAN request before it is answered. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withPlexRoutes(lan: (path: String) -> Unit, wan: () -> Unit = {}, block: suspend PlexRoutes.() -> Unit) = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave4a-plex-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wave4a-plex-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean(ModulePreferenceKeys.PREF_MODULE_PLEX, true)
            }
        }
        val secrets = InMemorySecretStore().apply {
            setPlexConfig(
                PlexConfig(
                    enabled = true,
                    accountToken = "acct-tok",
                    clientIdentifier = "cid-h42",
                    serverName = "PlexHome",
                    serverMachineId = "m1",
                    serverAccessToken = "srv-tok",
                    lanBaseUrls = listOf("http://192.168.1.50:32400"),
                    wanBaseUrls = listOf("https://wan.example.com:32400"),
                ),
            )
        }
        val lanCalls = CopyOnWriteArrayList<String>()
        val wanCalls = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                if (req.url.host == "192.168.1.50") {
                    lanCalls += path
                    lan(path)
                } else {
                    wanCalls += path
                    wan()
                }
                val body = when (path) {
                    "/identity" -> """{"MediaContainer":{"machineIdentifier":"m1","friendlyName":"PlexHome"}}"""
                    "/library/sections" -> """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
                    "/hubs" -> """{"MediaContainer":{"Hub":[]}}"""
                    "/library/metadata/show" ->
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"show","type":"show","title":"Show","contentRating":"TV-PG"}]}}"""
                    "/library/metadata/show/children" ->
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"s1","type":"season","title":"Season 1"}]}}"""
                    else -> """{"MediaContainer":{"Metadata":[]}}"""
                }
                jsonResponse(req, 200, body)
            }
            .build()

        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            secretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = FakeSlot0Engine(),
            httpClient = IptvHttpClient(client),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        enabledModules = cur.enabledModules.copy(plex = true),
                        plex = cur.plex.copy(isConfigured = true, homeSessionLocked = false),
                    )
                }
                // The first race picks LAN.
                assertEquals(LAN, store.plexController.raceEndpoints(forceRefresh = true)?.baseUrl)
                PlexRoutes(store, db, lanCalls, wanCalls).block()
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            client.shutdownForTest()
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun h42_plexTransportFailureInvalidatesDeadLanRouteAndRetriesBackupOnce() {
        for (failure in listOf(IOException("LAN dropped"), SocketTimeoutException("timeout"))) {
            val lanAlive = AtomicBoolean(true)
            withPlexRoutes(lan = { if (!lanAlive.get()) throw failure }) {
                // Roaming off LAN: LAN dies, WAN stays reachable.
                lanAlive.set(false)
                store.plexController.loadHomeHubs(forceRefresh = true)
                withTimeout(5_000) {
                    store.uiState.first {
                        it.plex.activeBaseUrl == "https://wan.example.com:32400" &&
                            it.plex.sections.any { sec -> sec.key == "1" } &&
                            !it.plex.isLoadingHome
                    }
                }
                assertEquals("Failed LAN request should attempt once before failing over", 1, lanCalls.count { it == "/library/sections" })
                assertTrue("WAN backup should be used after bounded re-race", "/library/sections" in wanCalls)
                assertFalse(store.uiState.value.plex.isLoadingHome)
            }
        }
    }

    @Test
    fun slowPlexServerThatStillAnswersKeepsItsLanRoute() =
        withPlexRoutes(lan = { if (it == "/library/sections") throw SocketTimeoutException("timeout") }) {
            store.plexController.loadHomeHubs(forceRefresh = true)
            withTimeout(5_000) { store.uiState.first { !it.plex.isLoadingHome && it.plex.errorMessage != null } }
            assertEquals(1, lanCalls.count { it == "/library/sections" })
            assertFalse("/library/sections" in wanCalls)
            assertEquals(LAN, store.uiState.value.plex.activeBaseUrl)
        }

    @Test
    fun timedOutPlexProgressIsSentOnceAndQueued() =
        withPlexRoutes(lan = { if (it == "/:/timeline") throw SocketTimeoutException("timeout") }) {
            val movie = PlexMediaItem(ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Movie", durationMs = 100_000L)
            store.plexController.reportTimelineTransition(movie, "session", "paused", 30_000L, 100_000L, owner = null)
            val queued = withTimeout(5_000) {
                while (db.plexOfflineProgressOutboxDao().getPending().isEmpty() || lanCalls.count { it == "/identity" } < 2) delay(10)
                db.plexOfflineProgressOutboxDao().getPending()
            }
            assertEquals(listOf("42" to 30_000L), queued.map { it.ratingKey to it.positionMs })
            assertEquals(1, (lanCalls + wanCalls).count { it == "/:/timeline" })
            assertEquals(LAN, store.uiState.value.plex.activeBaseUrl)
        }

    @Test
    fun plexShowAndItsSeasonsLoadTogether() {
        val seasonsRequested = CountDownLatch(1)
        val together = AtomicBoolean(false)
        withPlexRoutes(
            lan = {
                if (it == "/library/metadata/show/children") seasonsRequested.countDown()
                if (it == "/library/metadata/show") together.set(seasonsRequested.await(3, TimeUnit.SECONDS))
            },
        ) {
            store.plexController.openItemDetail(PlexMediaItem(ratingKey = "show", key = "/library/metadata/show", type = "show", title = "Show"))
            val detail = withTimeout(8_000) { store.uiState.first { it.plex.detailChildren.isNotEmpty() } }.plex
            assertTrue("The seasons must not wait for the show's own details", together.get())
            assertEquals("The seasons inherit the rating that arrived with the show", "TV-PG", detail.detailChildren.single().contentRating)
            assertFalse(detail.isLoadingDetail)
        }
    }

    @Test
    fun plexSearchThatOutlivesItsModuleReportsNoError() {
        val alive = AtomicBoolean(true)
        val searching = AtomicBoolean(false)
        val probing = CountDownLatch(1)
        val release = CountDownLatch(1)
        withPlexRoutes(
            lan = {
                if (!alive.get() && searching.get()) {
                    probing.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                if (!alive.get()) throw IOException("LAN unreachable")
            },
            wan = { if (!alive.get()) throw IOException("WAN unreachable") },
        ) {
            try {
                alive.set(false)
                assertEquals(null, store.plexController.raceEndpoints(forceRefresh = true))
                searching.set(true)
                store.plexController.search("movie")
                assertTrue(withContext(Dispatchers.IO) { probing.await(5, TimeUnit.SECONDS) })
                store.uiStateHolder.update { it.copy(enabledModules = it.enabledModules.copy(plex = false)) }
            } finally {
                release.countDown()
            }
            withTimeout(5_000) { store.uiState.first { !it.plex.isLoadingItems } }
            assertEquals(null, store.uiState.value.plex.errorMessage)
        }
    }


    private companion object {
        const val LAN = "http://192.168.1.50:32400"
    }
}
