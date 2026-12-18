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
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.nio.file.Files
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
    fun h40_pictureInPictureSurvivesBackgroundForVodAndStopsWhenPipCloses() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave4a-h40-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean("bg_audio_enabled", false)
            }
        }
        val engine = FakeSlot0Engine()
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = engine,
            autoStartStartupLoads = false,
            mainImmediate = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
        )
        try {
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
        } finally {
            store.onCleared()
            scope.cancel()
            runCatching { db.close() }
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun h42_plexTransportFailureInvalidatesDeadLanRouteAndRetriesBackupOnce() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave4a-h42-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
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
        val lanAlive = AtomicBoolean(true)
        val lanSectionCalls = AtomicInteger(0)
        val wanSectionCalls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.startsWith("http://192.168.1.50:32400/identity") -> {
                        if (!lanAlive.get()) throw IOException("LAN unreachable")
                        jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1","friendlyName":"PlexHome"}}""")
                    }
                    url.startsWith("http://192.168.1.50:32400/library/sections") -> {
                        lanSectionCalls.incrementAndGet()
                        if (!lanAlive.get()) throw IOException("LAN dropped")
                        jsonResponse(req, 200, """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}""")
                    }
                    url.startsWith("https://wan.example.com:32400/identity") ->
                        jsonResponse(req, 200, """{"MediaContainer":{"machineIdentifier":"m1","friendlyName":"PlexHome"}}""")
                    url.startsWith("https://wan.example.com:32400/library/sections") -> {
                        wanSectionCalls.incrementAndGet()
                        jsonResponse(req, 200, """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}""")
                    }
                    url.contains("/hubs") ->
                        jsonResponse(req, 200, """{"MediaContainer":{"Hub":[]}}""")
                    else ->
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[]}}""")
                }
            }
            .build()

        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            secretStore = secrets,
            plexSecretStore = secrets,
            dbProvider = { db },
            playbackEngine = FakeSlot0Engine(),
            httpClient = IptvHttpClient(client),
            autoStartStartupLoads = false,
            mainImmediate = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            store.uiStateHolder.update { cur ->
                cur.copy(
                    enabledModules = cur.enabledModules.copy(plex = true),
                    plex = cur.plex.copy(isConfigured = true, homeSessionLocked = false),
                )
            }
            // 1. Initial race picks LAN.
            val initialWinner = store.plexController.raceEndpoints(forceRefresh = true)
            assertEquals("http://192.168.1.50:32400", initialWinner?.baseUrl)

            // 2. Simulate roaming off LAN -> LAN dies, WAN stays reachable.
            lanAlive.set(false)
            store.plexController.loadHomeHubs(forceRefresh = true)
            withTimeout(5_000) {
                store.uiState.first {
                    it.plex.activeBaseUrl == "https://wan.example.com:32400" &&
                        it.plex.sections.any { sec -> sec.key == "1" } &&
                        !it.plex.isLoadingHome
                }
            }
            assertEquals("Failed LAN request should attempt once before failing over", 1, lanSectionCalls.get())
            assertTrue("WAN backup should be used after bounded re-race", wanSectionCalls.get() >= 1)
            assertFalse(store.uiState.value.plex.isLoadingHome)
        } finally {
            store.onCleared()
            scope.cancel()
            runCatching { db.close() }
            tmpDir.deleteRecursively()
        }
    }
}
