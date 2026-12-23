package com.dialbird.app.windows.desktop.player

import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import com.sun.jna.Platform
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Opens files mpv does not recognise through the whole store and the desktop player. */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopUnplayableFileTest {
    private val mpv = FakeLibMpvApi().apply { loadError = LibMpvNative.MPV_ERROR_UNKNOWN_FORMAT }
    private val conversions = CopyOnWriteArrayList<String>()
    private val failures = AtomicInteger()

    @After
    fun tearDown() {
        LibMpvNative.apiForTest = null
    }

    /** A Plex and a Jellyfin server whose original files and conversions exist. */
    private val mediaServers = IptvHttpClient(
        IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("192.168.0.50"))
            },
            defaultAllowPrivateLan = true,
        ).newBuilder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            val body = when {
                "/identity" in url -> """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}"""
                "/transcode/universal/decision" in url && "directPlay=1" in url ->
                    """{"MediaContainer":{"generalDecisionCode":1000,"directPlayDecisionCode":1000}}"""
                "/transcode/universal/decision" in url -> {
                    conversions += url
                    """{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001,"Metadata":[{"Media":[{"container":"mpegts","bitrate":8000,"Part":[{"Stream":[{"streamType":1,"codec":"h264","decision":"transcode"}]}]}]}]}}"""
                }
                "/library/metadata/7" in url ->
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"7","type":"movie","title":"Film","duration":6000000,"Media":[{"id":1,"container":"mkv","Part":[{"id":2,"key":"/library/parts/2/file.mkv","duration":6000000,"container":"mkv","Stream":[{"id":3,"streamType":1,"codec":"hevc"}]}]}]}]}}"""
                "/PlaybackInfo" in url -> {
                    val request = okio.Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
                    val direct = "\"EnableDirectPlay\":true" in request
                    if (!direct) conversions += url
                    """{"PlaySessionId":"s$direct","MediaSources":[{"Id":"ms1","Container":"mkv","SupportsDirectPlay":$direct,"SupportsTranscoding":true,"TranscodingUrl":"/videos/7/master.m3u8?PlaySessionId=s$direct","MediaStreams":[]}]}"""
                }
                else -> """{"MediaContainer":{"size":0}}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private fun runStore(block: suspend (DialbirdStore) -> Unit) = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-unplayable-").toFile()
        val main = Executors.newSingleThreadExecutor { Thread(it, "dialbird-unplayable-main") }.asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val scope = CoroutineScope(SupervisorJob() + main)
        val engine = LibMpvPlaybackEngine(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            audioEndpointMonitor = null,
        )
        engine.addListener(object : PlaybackEngineListener {
            override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                if (event.isUnrecognizedFormat) failures.incrementAndGet()
            }
        })
        db.playlistSourceDao().upsert(
            PlaylistSourceEntity(
                id = "src-1", name = "Films", sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, maxConnections = 2, enabled = true,
            ),
        )
        val secrets = InMemorySecretStore().apply {
            setSecrets("src-1", SourceSecrets(playlistUrl = "http://192.168.0.50/list.m3u"))
            setPlexConfig(
                PlexConfig(
                    enabled = true, accountToken = "token", serverAccessToken = "token", serverName = "Den", serverMachineId = "srv-1",
                    lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"), clientIdentifier = "client",
                ),
            )
            setJellyfinConfig(
                JellyfinConfig(
                    enabled = true, serverUrl = "http://192.168.0.50:8096", serverName = "Den", userId = "u1", username = "sam",
                    accessToken = "tok", deviceId = "dev-1",
                ),
            )
        }
        val store = withContext(main) {
            DialbirdStore(
                parentScope = scope, prefs = InMemoryPreferencesStore(), secretStore = secrets, dbProvider = { db },
                playbackEngine = engine, httpClient = mediaServers, mainImmediate = main,
            )
        }
        try {
            withContext(main) {
                store.onForegroundStart()
                store.setEnabledAppModules(EnabledAppModules(iptvVod = true, plex = true, jellyfin = true))
            }
            withTimeout(10_000L) {
                store.uiState.first { st -> st.sources.isNotEmpty() && st.plex.isConfigured && st.jellyfin.isConfigured }
            }
            block(store)
        } finally {
            withContext(main) { store.onCleared() }
            scope.coroutineContext[Job]?.cancelAndJoin()
            engine.shutdown()
            db.close()
            Dispatchers.resetMain()
            main.close()
            tempDir.deleteRecursively()
        }
    }

    private suspend fun DialbirdStore.awaitError() = withTimeout(30_000L) { uiState.first { it.singlePlayer.errorMessage != null } }

    private fun film(url: String) = VodCatalogItem(
        id = "film", sourceId = "src-1", kind = VodKind.MOVIE, title = "Film", categoryId = "", categoryName = "", streamRef = url,
    )

    private fun assertFilmEndsInAnError(url: String) = runStore { store ->
        withContext(Dispatchers.Main) { store.openIptvVodPlayback(film(url)) }
        store.awaitError()
        // The first open, one retry in another format, then the usual limited retries.
        assertEquals(5, failures.get())
    }

    @Test
    fun filmThatIsNotMediaEndsInAnError() {
        LibMpvNative.apiForTest = mpv
        assertFilmEndsInAnError("http://127.0.0.1:9/film.mkv")
        assertEquals(5, mpv.loads.size)
    }

    @Test
    fun filmThatIsNotMediaEndsInAnErrorWithTheRealPlayer() {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, 65_536)
                runCatching { exchange.responseBody.use { it.write(ByteArray(65_536)) } }
            }
            start()
        }
        try {
            assertFilmEndsInAnError("http://127.0.0.1:${server.address.port}/film.mkv")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun filmWhoseAddressIsRefusedEndsInAnError() {
        LibMpvNative.apiForTest = mpv
        runStore { store ->
            withContext(Dispatchers.Main) { store.openIptvVodPlayback(film("ftp://192.168.0.50/film.mkv")) }
            store.awaitError()
            assertEquals(0, mpv.loads.size)
        }
    }

    @Test
    fun plexAndJellyfinConvertOnceBeforeTheErrorIsShown() {
        LibMpvNative.apiForTest = mpv
        val opens = listOf<(DialbirdStore) -> Unit>(
            { it.openPlexPlayback(PlexMediaItem(ratingKey = "7", key = "/library/metadata/7", type = "movie", title = "Film", durationMs = 6_000_000L)) },
            { it.openJellyfinPlayback(JellyfinItem(id = "7", name = "Film", type = "Movie", libraryViewName = "Movies")) },
        )
        for (open in opens) {
            conversions.clear()
            failures.set(0)
            mpv.loads.clear()
            runStore { store ->
                withContext(Dispatchers.Main) { open(store) }
                store.awaitError()
                assertEquals(conversions.toString(), 1, conversions.size)
                assertEquals("the original file, then the conversion as any other file", 6, failures.get())
                assertFalse("the conversion must start playing", mpv.loads[1].paused)
            }
        }
    }
}
