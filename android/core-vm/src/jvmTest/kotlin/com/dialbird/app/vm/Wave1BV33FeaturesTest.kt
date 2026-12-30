package com.dialbird.app.vm

import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.recording.Recording
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.shutdownForTest

@OptIn(ExperimentalCoroutinesApi::class)
class Wave1BV33FeaturesTest {

    private data class OpenedCall(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    )

    private class FakePlaybackEngine : PlaybackEngine {
        val openedCalls = CopyOnWriteArrayList<OpenedCall>()
        val seekCalls = CopyOnWriteArrayList<Pair<Int, Long>>()
        val audioGainCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        private val nextPrepGen = AtomicLong(1L)
        @Volatile var simulatedPositionMs: Long = 0L
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.getOrPut(slotId) { FakeSlotHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            _slots.update { it - slotId }
            listeners.forEach { it.onPoolChanged() }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }
        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }

        fun emitBackend(slotId: Int, backend: String) {
            _slots.update { cur ->
                val prev = cur[slotId] ?: PlayerSlotState(slotId = slotId)
                cur + (slotId to prev.copy(activeEngineBackend = backend))
            }
        }

        fun showFirstFrame(slot: PlayerSlotState) {
            listeners.forEach { it.onFirstVideoFrame(slot.slotId, slot.currentStreamUrl) }
        }

        private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedCalls.add(OpenedCall(slotId, request, config))
                val gen = nextPrepGen.getAndIncrement()
                _slots.update { cur ->
                    cur + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            format = config.forcedFormat,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            prepGen = gen,
                            currentStreamUrl = request.url,
                            hasMediaItem = true,
                            hasMediaSession = config.enableMediaSession,
                            audioGainPercent = config.engineConfig.clampedAudioGainPercent,
                            activeEngineBackend = if (config.engineConfig.playbackEnginePreference == PlaybackEnginePreference.COMPATIBILITY) {
                                "CompatPlayer"
                            } else {
                                "Media3"
                            },
                        )
                    )
                }
                listeners.forEach { listener ->
                    listener.onPoolChanged()
                    listener.onPlaybackActivityChanged()
                    listener.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY)
                }
            }

            override fun play() {
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(playWhenReady = true, isPlaying = true))
                }
            }

            override fun pause() {
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(playWhenReady = false, isPlaying = false))
                }
            }

            override fun seekTo(positionMs: Long) {
                simulatedPositionMs = positionMs
                seekCalls.add(slotId to positionMs)
            }

            override fun currentPositionMs(): Long? = simulatedPositionMs

            override fun stop() {
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(playWhenReady = false, isPlaying = false, status = SlotPlaybackStatus.IDLE))
                }
            }

            override fun setVolume(volume: Float) {}
            override fun setPlaybackSpeed(speed: Float) {}
            override fun setAudioDelayMs(delayMs: Long) {}
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}

            override fun setAudioGainPercent(percent: Int) {
                val clamped = PlaybackConstants.clampAudioGainPercent(percent)
                audioGainCalls.add(slotId to clamped)
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(audioGainPercent = clamped))
                }
            }

            override fun selectTrack(type: TrackType, trackId: String?) {}
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }
    }

    private fun jsonResponse(request: Request, code: Int, jsonBody: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(jsonBody.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun emptyResponse(request: Request, code: Int, contentLength: Long? = null): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299 || code == 207) "OK" else "ERR")
            .apply {
                if (contentLength != null) header("Content-Length", contentLength.toString())
            }
            .body(ByteArray(0).toResponseBody(null))
            .build()

    private fun createHarness(
        interceptor: Interceptor? = null,
        dvrPlatform: DvrPlatform? = null,
        configureDb: suspend (DialbirdDatabase, InMemorySecretStore) -> Unit = { _, _ -> },
    ): TestHarness = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-v33-test-main").apply { isDaemon = true }
        }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var tempDir: File? = null
        var db: DialbirdDatabase? = null
        var scope: CoroutineScope? = null
        var createdStore: DialbirdStore? = null
        var okHttpClient: OkHttpClient? = null
        fun releaseResources() {
            try {
                val curDb = db
                val curScope = scope
                if (curDb != null && curScope != null) {
                    runBlocking {
                        closeDatabaseAfterWork(
                            scope = curScope,
                            db = curDb,
                            store = createdStore,
                            onBeforeJoin = {
                                kotlinx.coroutines.withContext(mainDispatcher) { createdStore?.onCleared() }
                            },
                        )
                    }
                } else {
                    runBlocking {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            kotlinx.coroutines.withContext(mainDispatcher) { createdStore?.onCleared() }
                            scope?.coroutineContext?.get(Job)?.cancelAndJoin()
                            createdStore?.awaitDetachedShutdownWork()
                        }
                    }
                    curDb?.close()
                }
            } finally {
                okHttpClient?.shutdownForTest()
                tempDir?.deleteRecursively()
                Dispatchers.resetMain()
                mainDispatcher.close()
                mainExecutor.shutdownNow()
            }
        }
        try {
            Dispatchers.setMain(mainDispatcher)
            val dir = Files.createTempDirectory("dialbird-v33-test-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db")).also { db = it }
            val prefs = InMemoryPreferencesStore()
            val secretStore = InMemorySecretStore()
            configureDb(openedDb, secretStore)

            val okHttp = OkHttpClient.Builder().apply {
                if (interceptor != null) addInterceptor(interceptor)
            }.build().also { okHttpClient = it }
            val httpClient = IptvHttpClient(okHttp)
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { scope = it }
            val fakeEngine = FakePlaybackEngine()
            val downloadsDir = File(dir, "vod_downloads").apply { mkdirs() }
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = emptyList(),
                    scoresStale = false,
                    lastSuccessEpochSec = 0.0,
                )
            }
            val store = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                smbSecretStore = secretStore,
                jellyfinSecretStore = secretStore,
                tmdbSecretStore = secretStore,
                dvrPlatform = dvrPlatform,
                userSyncSecretStore = secretStore,
                vodDownloadPlatform = JvmVodDownloadPlatformHost(downloadsDir.absolutePath),
                dbProvider = { openedDb },
                playbackEngine = fakeEngine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspn,
                httpClient = httpClient,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDispatcher,
                autoStartStartupLoads = true,
            ).also { createdStore = it }
            store.onForegroundStart()
            TestHarness(
                store = store,
                db = openedDb,
                prefs = prefs,
                secretStore = secretStore,
                fakeEngine = fakeEngine,
                downloadsDir = downloadsDir,
                cleanup = ::releaseResources,
            )
        } catch (t: Throwable) {
            releaseResources()
            throw t
        }
    }

    private class TestHarness(
        val store: DialbirdStore,
        val db: DialbirdDatabase,
        val prefs: InMemoryPreferencesStore,
        val secretStore: InMemorySecretStore,
        val fakeEngine: FakePlaybackEngine,
        val downloadsDir: File,
        val cleanup: () -> Unit,
    )

    @Test
    fun profileLifecycleAndKidsModeIsolationAndPinGate(): Unit = runBlocking {
        val h = createHarness { db, secrets ->
            val src = PlaylistSourceEntity(
                id = "src-1",
                name = "Test Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
                enabled = true,
            )
            secrets.setSecrets(
                "src-1",
                SourceSecrets(
                    xtreamBaseUrl = "https://xtream.example.com",
                    xtreamUsername = "demoUser",
                    xtreamPassword = "demoPassValue",
                ),
            )
            val kidsChannel = ChannelEntity(
                channelId = "ch-kids",
                sourceId = "src-1",
                streamRef = "xtream:live:101",
                title = "US Cartoons HD",
                rawGroup = "Kids",
                bucket = "Kids",
                visibility = "visible",
            )
            val sportsChannel = ChannelEntity(
                channelId = "ch-sports",
                sourceId = "src-1",
                streamRef = "xtream:live:102",
                title = "US Sports Live",
                rawGroup = "Sports",
                bucket = "Sports",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(kidsChannel, sportsChannel))
        }
        try {
            val store = h.store
            withTimeout(10_000) {
                store.uiState.first {
                    it.allEnabledChannels.size == 2 && it.profiles.any { p -> p.id == UserProfileEntity.DEFAULT_ID }
                }
            }
            // Only default profile -> showProfilePicker stays false
            assertFalse(store.uiState.value.showProfilePicker)

            // Add PIN to default profile and create isolated Kids profile
            store.updateProfile(UserProfileEntity.DEFAULT_ID, pin = "2468")
            val kidsProfile = store.createProfile(
                name = "Little Bird",
                avatarColor = "#F472B6",
                isKidsProfile = true,
                allowedGroupsJson = """["Kids"]""",
                countryFilterJson = """["US"]""",
            )
            assertTrue(kidsProfile.isKidsProfile)
            assertEquals(2, store.uiState.value.profiles.size)

            // Adult favorites ch-sports
            store.toggleFavorite("ch-sports")
            withTimeout(5_000) {
                store.uiState.first { "ch-sports" in it.favoriteChannelIds }
            }

            // Switch to Kids profile
            assertTrue(store.switchProfile(kidsProfile.id))
            withTimeout(5_000) {
                store.uiState.first { st ->
                    st.activeProfile.id == kidsProfile.id &&
                        st.visibleChannels.map { it.channelId } == listOf("ch-kids") &&
                        "ch-sports" !in st.favoriteChannelIds
                }
            }
            assertTrue(store.uiState.value.isKidsModeRestricted)

            // A result from the adult profile's external player can arrive after this switch.
            val progress = PlaybackProgressEntity(
                itemKey = "replay:game", itemType = "replay", itemId = "game", title = "Game",
                positionMs = 10_000, durationMs = 30_000, updatedAtEpochMs = System.currentTimeMillis(),
            )
            val dao = h.db.playbackProgressDao()
            val kidsProgress = progress.copy(profileId = kidsProfile.id)
            dao.upsertAll(listOf(progress, kidsProgress))
            store.clearWatchProgress(progress.itemKey, UserProfileEntity.DEFAULT_ID)
            withTimeout(5_000) {
                dao.observeAll(profileId = UserProfileEntity.DEFAULT_ID).first { rows -> rows.none { it.itemKey == progress.itemKey } }
            }
            assertEquals(kidsProgress, dao.getByKey(progress.itemKey, kidsProfile.id))

            val savedRecording = Recording(
                id = "saved-game", channelId = "ch-sports", sourceId = "source", channelTitle = "Sports",
                groupKey = "", feedKey = "", title = "Recorded game", startMs = 0L, endMs = 60_000L,
            )
            store.saveRecordingWatchProgress(savedRecording, 15_000L, 60_000L, profileId = UserProfileEntity.DEFAULT_ID)
            val recordingKey = PlaybackProgressEntity.buildKey("recording", savedRecording.id)
            withTimeout(5_000) {
                dao.observeAll(profileId = UserProfileEntity.DEFAULT_ID).first { rows -> rows.any { it.itemKey == recordingKey } }
            }
            assertNull(dao.getByKey(recordingKey, kidsProfile.id))

            // Kids profile can favorite Kids channel cleanly, isolated from Default profile
            store.toggleFavorite("ch-kids")
            withTimeout(5_000) {
                store.uiState.first { "ch-kids" in it.favoriteChannelIds }
            }

            // Kids channel tunes and records profile-scoped recent, while Sports channel is blocked
            val kidsCh = store.uiState.value.visibleChannels.first { it.channelId == "ch-kids" }
            val sportsCh = h.db.channelDao().getById("ch-sports")!!
            assertEquals("Cartoons", kidsCh.title)
            assertEquals("US Cartoons HD", store.resolveAuthoritativeChannel(kidsCh).title)
            assertTrue(store.allowsChannelWithPrefs(kidsCh))
            assertTrue(store.parentalSession.compileChannelPredicate()(kidsCh))
            assertFalse(store.allowsChannelWithPrefs(kidsCh.copy(title = "UK | Cartoons"), profile = kidsProfile.copy(countryFilterJson = """["UK"]""")))
            assertFalse(store.allowsChannelWithPrefs(sportsCh))

            store.openChannelInSinglePlayer(kidsCh)
            val slot = withTimeout(5_000) { h.fakeEngine.slots.first { it[0]?.channelId == "ch-kids" }.getValue(0) }
            assertTrue("ch-kids" !in store.uiState.value.recentChannelIds)
            h.fakeEngine.showFirstFrame(slot)
            withTimeout(5_000) {
                store.uiState.first { "ch-kids" in it.recentChannelIds }
            }

            // Locked Kids Mode blocks creating/deleting profiles & deleting downloads
            var mutationBlocked = false
            try {
                store.createProfile("Unauthorized")
            } catch (_: IllegalStateException) {
                mutationBlocked = true
            }
            assertTrue(mutationBlocked)
            assertFalse(store.deleteProfile(UserProfileEntity.DEFAULT_ID))

            // Exiting Kids Mode requires Admin/Parental PIN
            assertFalse(store.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "0000"))
            assertEquals(kidsProfile.id, store.uiState.value.activeProfile.id)

            // Unlock Kids Settings with valid PIN
            assertFalse(store.unlockKidsSettings("9999"))
            assertTrue(store.unlockKidsSettings("2468"))
            assertFalse(store.uiState.value.isKidsModeRestricted)
            store.lockKidsSettings()
            assertTrue(store.uiState.value.isKidsModeRestricted)

            // Switch back to Default with valid PIN -> restores Default favorites and isolates Kids recents/favorites
            assertTrue(store.switchProfile(UserProfileEntity.DEFAULT_ID, pinInput = "2468"))
            withTimeout(5_000) {
                store.uiState.first { st ->
                    st.activeProfile.id == UserProfileEntity.DEFAULT_ID &&
                        "ch-sports" in st.favoriteChannelIds &&
                        "ch-kids" !in st.favoriteChannelIds &&
                        "ch-kids" !in st.recentChannelIds &&
                        st.visibleChannels.size == 2
                }
            }
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun playManualCatchupAndCatchupDiagnosticsAndRedaction(): Unit = runBlocking {
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (req.method == "HEAD") {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp2t")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            } else {
                emptyResponse(req, 404)
            }
        }
        val h = createHarness(interceptor = interceptor) { db, secrets ->
            val src = PlaylistSourceEntity(
                id = "src-cu",
                name = "Catchup Source",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
                enabled = true,
            )
            secrets.setSecrets(
                "src-cu",
                SourceSecrets(
                    xtreamBaseUrl = "https://catchup.example.com",
                    xtreamUsername = "probeUser123",
                    xtreamPassword = "probeSecretPassword99",
                ),
            )
            val ch = ChannelEntity(
                channelId = "ch-cu",
                sourceId = "src-cu",
                streamRef = "xtream:live:555",
                title = "Archive News HD",
                bucket = "News",
                visibility = "visible",
                hasCatchup = true,
                catchupType = "xc",
                catchupDays = 7,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
        }
        try {
            val store = h.store
            withTimeout(10_000) {
                store.uiState.first { it.allEnabledChannels.any { c -> c.channelId == "ch-cu" } }
            }
            val ch = store.uiState.value.allEnabledChannels.first { it.channelId == "ch-cu" }
            val startEpoch = (System.currentTimeMillis() / 1000L) - 7200L

            store.playManualCatchup(ch, startEpochSec = startEpoch, durationMinutes = 90)
            withTimeout(5_000) {
                store.uiState.first {
                    it.singlePlayer.isSinglePlayerOpen &&
                        it.singlePlayer.isCatchupPlayback &&
                        !it.singlePlayer.isLiveStream
                }
                while (h.fakeEngine.openedCalls.isEmpty()) kotlinx.coroutines.delay(20)
            }
            val opened = h.fakeEngine.openedCalls.lastOrNull()
            assertNotNull(opened)
            assertTrue(opened!!.request.url.contains("catchup.example.com"))
            assertTrue(opened.request.url.contains("90"))

            store.runCatchupDiagnostics(ch)
            withTimeout(5_000) {
                store.uiState.first { !it.catchupDiagnostics.isLoading && it.catchupDiagnostics.report != null }
            }
            val report = store.uiState.value.catchupDiagnostics.report!!
            assertTrue(report.hasCatchupFlag)
            assertTrue(report.urlConstructed)
            assertTrue(report.probeReachable)
            assertEquals(200, report.httpStatusCode)
            // Credentials MUST be redacted in the diagnostic report
            assertFalse(report.resolvedSampleUrlRedacted.contains("probeUser123"))
            assertFalse(report.resolvedSampleUrlRedacted.contains("probeSecretPassword99"))

            store.dismissCatchupDiagnostics()
            assertNull(store.uiState.value.catchupDiagnostics.report)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun audioGainClampingChannelPrefAndDualEnginePreference(): Unit = runBlocking {
        val h = createHarness { db, secrets ->
            val src = PlaylistSourceEntity(
                id = "src-eng",
                name = "Engine Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
                enabled = true,
            )
            secrets.setSecrets("src-eng", SourceSecrets())
            val ch = ChannelEntity(
                channelId = "ch-eng",
                sourceId = "src-eng",
                streamRef = "https://stream.example.invalid/live/1.m3u8",
                title = "Engine Channel",
                bucket = "General",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
        }
        try {
            val store = h.store
            withTimeout(10_000) {
                store.uiState.first { it.allEnabledChannels.any { c -> c.channelId == "ch-eng" } }
            }
            store.setAudioGainPercent(280)
            assertEquals(PlaybackConstants.MAX_AUDIO_GAIN_PERCENT, store.uiState.value.audioGainPercent)
            store.setAudioGainPercent(40)
            assertEquals(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT, store.uiState.value.audioGainPercent)

            store.setPlaybackEnginePreference(PlaybackEnginePreference.COMPATIBILITY)
            assertEquals(PlaybackEnginePreference.COMPATIBILITY, store.uiState.value.playbackEnginePreference)

            // Per-channel override
            store.setAudioGainPercent(175, channelId = "ch-eng")
            store.setPlaybackEnginePreference(PlaybackEnginePreference.PRIMARY, channelId = "ch-eng")
            withTimeout(5_000) {
                store.uiState.first {
                    val cp = it.channelPrefs["ch-eng"]
                    cp?.audioGainPercent == 175 && cp.preferredEngine == PlaybackEnginePreference.PRIMARY.name
                }
            }

            val ch = store.uiState.value.allEnabledChannels.first { it.channelId == "ch-eng" }
            store.openChannelInSinglePlayer(ch)
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeEngineBackend == "Media3" }
            }
            val opened = h.fakeEngine.openedCalls.last()
            assertEquals(175, opened.config.engineConfig.audioGainPercent)
            assertEquals(PlaybackEnginePreference.PRIMARY, opened.config.engineConfig.playbackEnginePreference)
            assertEquals(PlaybackEnginePreference.PRIMARY, opened.request.preferredEngine)

            // Live gain update pushes directly to slot0Handle
            store.setAudioGainPercent(155, channelId = "ch-eng")
            assertTrue(h.fakeEngine.audioGainCalls.any { it == (0 to 155) })
            assertEquals(155, store.uiState.value.singlePlayer.audioGainPercent)

            // Backend state updates surface cleanly to SinglePlayer UI state
            h.fakeEngine.emitBackend(0, "libmpv")
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.activeEngineBackend == "libmpv" }
            }
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun jellyfinMediaSegmentsLoadMatchAndSkip(): Unit = runBlocking {
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/Items/jf-ep-1/PlaybackInfo") -> jsonResponse(
                    req,
                    200,
                    """
                    {
                      "PlaySessionId": "sess-1",
                      "MediaSources": [{
                        "Id": "ms-1",
                        "Container": "mp4",
                        "SupportsDirectPlay": true,
                        "SupportsDirectStream": true,
                        "SupportsTranscoding": true,
                        "MediaStreams": []
                      }]
                    }
                    """.trimIndent(),
                )
                path.endsWith("/MediaSegments/jf-ep-1") -> jsonResponse(
                    req,
                    200,
                    """
                    {
                      "Items": [
                        {"Id": "seg-intro", "Type": "Intro", "StartTicks": 100000000, "EndTicks": 450000000},
                        {"Id": "seg-outro", "Type": "Outro", "StartTicks": 1200000000, "EndTicks": 1400000000}
                      ]
                    }
                    """.trimIndent(),
                )
                path.contains("/Sessions/Playing") -> emptyResponse(req, 204)
                else -> emptyResponse(req, 200)
            }
        }
        val h = createHarness(interceptor = interceptor) { _, secrets ->
            secrets.setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "https://jellyfin.example.com",
                    userId = "user-1",
                    accessToken = "jf-token-test",
                    deviceId = "dev-test-1",
                    serverName = "Home Jellyfin",
                ),
            )
        }
        try {
            val store = h.store
            withTimeout(5_000) {
                store.uiState.first { it.jellyfin.isConfigured }
            }
            val item = JellyfinItem(
                id = "jf-ep-1",
                name = "Pilot",
                type = "Episode",
                seriesId = "jf-ser-1",
                seriesName = "Example Show",
                seasonNumber = 1,
                episodeNumber = 1,
                libraryViewName = "TV Shows",
            )
            store.openJellyfinPlayback(item)
            withTimeout(10_000) {
                store.uiState.first {
                    it.singlePlayer.isSinglePlayerOpen &&
                        it.singlePlayer.isJellyfinPlayback &&
                        it.singlePlayer.activeMediaSegments.size == 2
                }
            }
            val intro = store.activeSkipSegment(20_000L)
            assertNotNull(intro)
            assertEquals(MediaSegmentType.INTRO, intro!!.type)
            assertEquals(45_000L, intro.endMs)
            assertNull(store.activeSkipSegment(60_000L))
            assertEquals(MediaSegmentType.OUTRO, store.activeSkipSegment(125_000L)?.type)

            h.fakeEngine.simulatedPositionMs = 20_000L
            store.skipActiveMediaSegment()
            assertTrue(h.fakeEngine.seekCalls.any { it == (0 to 45_000L) })

            store.closeSinglePlayer()
            assertTrue(store.uiState.value.singlePlayer.activeMediaSegments.isEmpty())
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun vodDownloadControllerEnqueuePauseResumeDeleteAndOfflinePlayback(): Unit = runBlocking {
        val gateReached = CountDownLatch(1)
        val releasePauseHold = CountDownLatch(1)
        val allowComplete = AtomicBoolean(false)
        val bytesPayload = "FAKE-MP4-STREAM-PAYLOAD-0123456789".encodeToByteArray()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (!allowComplete.get()) {
                gateReached.countDown()
                // Hold stream until pauseVodDownload fires or safety cap
                releasePauseHold.await(5, TimeUnit.SECONDS)
                throw IOException("Paused")
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Length", bytesPayload.size.toString())
                .body(bytesPayload.toResponseBody("video/mp4".toMediaType()))
                .build()
        }
        val h = createHarness(interceptor = interceptor) { db, secrets ->
            val src = PlaylistSourceEntity(
                id = "src-vod",
                name = "VOD Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
                enabled = true,
            )
            secrets.setSecrets("src-vod", SourceSecrets())
            db.playlistSourceDao().upsert(src)
        }
        try {
            val store = h.store
            withTimeout(5_000) {
                store.uiState.first { it.sources.any { s -> s.id == "src-vod" } }
            }

            val downloadId = store.enqueueVodDownload(
                sourceId = "src-vod",
                itemKind = "iptv_movie",
                itemId = "mov-42",
                title = "Offline Demo Film",
                streamRef = "https://cdn.example.com/movies/demo.mp4",
                containerExt = "mp4",
            )
            assertTrue(downloadId.isNotBlank())
            assertTrue(gateReached.await(5, TimeUnit.SECONDS))

            // Pause transitions record cleanly to PAUSED
            store.pauseVodDownload(downloadId)
            releasePauseHold.countDown()
            withTimeout(5_000) {
                store.uiState.first { st ->
                    st.vodDownloads.firstOrNull { it.downloadId == downloadId }?.status == VodDownloadEntity.STATUS_PAUSED
                }
            }

            // Resume completes download and writes file inside downloadsDir
            allowComplete.set(true)
            store.resumeVodDownload(downloadId)
            withTimeout(5_000) {
                store.uiState.first { st ->
                    st.vodDownloads.firstOrNull { it.downloadId == downloadId }?.status == VodDownloadEntity.STATUS_COMPLETED
                }
            }
            val completed = store.uiState.value.vodDownloads.first { it.downloadId == downloadId }
            val localFile = File(completed.localPath)
            assertTrue(localFile.exists())
            assertEquals(bytesPayload.size.toLong(), localFile.length())

            // Play offline file opens file:// URI in slot 0 without touching remote network
            store.playOfflineDownload(downloadId)
            withTimeout(5_000) {
                store.uiState.first {
                    it.singlePlayer.isSinglePlayerOpen &&
                        it.singlePlayer.isOfflinePlayback &&
                        it.singlePlayer.activeEngineBackend.isNotEmpty()
                }
            }
            val opened = h.fakeEngine.openedCalls.last()
            assertTrue(opened.request.url.startsWith("file://"))

            // Delete removes DB record and local file
            store.deleteVodDownload(downloadId)
            withTimeout(5_000) {
                store.uiState.first { st -> st.vodDownloads.none { it.downloadId == downloadId } }
            }
            assertFalse(localFile.exists())
        } finally {
            releasePauseHold.countDown()
            h.cleanup()
        }
    }

    @Test
    fun tmdbSavedDuringStartupSurvivesCredentialHydration(): Unit = runBlocking {
        val readingStartupConfig = CountDownLatch(1)
        val continueStartup = CountDownLatch(1)
        val platform = object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override fun describeConfiguredTree(): String? {
                // Pause after the other credentials were read, before the startup UI commit.
                readingStartupConfig.countDown()
                check(continueStartup.await(10, TimeUnit.SECONDS))
                return null
            }
        }
        val h = createHarness(dvrPlatform = platform)
        try {
            assertTrue(readingStartupConfig.await(5, TimeUnit.SECONDS))
            h.store.setTmdbReadToken("saved-during-startup")
            withTimeout(5_000L) { h.store.uiState.first { it.tmdbConfigured } }
            continueStartup.countDown()
            val hydrated = withTimeout(5_000L) { h.store.uiState.first { it.startupCredentialsHydrated } }
            assertTrue(hydrated.tmdbConfigured)
            assertTrue(h.secretStore.getTmdbConfig().isConfigured)
        } finally {
            continueStartup.countDown()
            h.cleanup()
        }
    }

    @Test
    fun tmdbOptInEnrichmentZeroCallsWhenBlankAndCastFilter(): Unit = runBlocking {
        val networkHits = AtomicInteger(0)
        val interceptor = Interceptor { chain ->
            networkHits.incrementAndGet()
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/3/search/movie") -> jsonResponse(
                    req,
                    200,
                    """
                    {
                      "results": [{
                        "id": 9876,
                        "title": "Space Voyage",
                        "release_date": "2024-05-01",
                        "overview": "Test space movie.",
                        "poster_path": "/poster.jpg",
                        "backdrop_path": "/backdrop.jpg",
                        "vote_average": 8.4,
                        "genre_ids": [878]
                      }]
                    }
                    """.trimIndent(),
                )
                path.endsWith("/3/movie/9876/credits") -> jsonResponse(
                    req,
                    200,
                    """
                    {
                      "cast": [
                        {"name": "Jane Doe", "order": 0},
                        {"name": "John Smith", "order": 1}
                      ],
                      "crew": [
                        {"name": "Alex Director", "job": "Director"}
                      ]
                    }
                    """.trimIndent(),
                )
                else -> emptyResponse(req, 404)
            }
        }
        val h = createHarness(interceptor = interceptor)
        try {
            val store = h.store
            withTimeout(5_000L) { store.uiState.first { it.startupCredentialsHydrated } }
            store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = true))
            assertFalse(store.uiState.value.tmdbConfigured)

            // ZERO network calls when TMDB token is blank
            val unconfiguredResult = store.enrichVodMetadataNow(VodKind.MOVIE, "Space Voyage", "2024")
            assertNull(unconfiguredResult)
            assertEquals(0, networkHits.get())

            // Configure opt-in TMDB token (VM-M-21 persists off-main on ioDispatcher)
            store.setTmdbReadToken("tmdb-user-token-xyz")
            withTimeout(5_000L) { store.uiState.first { it.tmdbConfigured } }
            assertTrue(store.uiState.value.tmdbConfigured)

            val enriched = store.enrichVodMetadataNow(VodKind.MOVIE, "Space Voyage", "2024")
            assertNotNull(enriched)
            assertEquals(9876, enriched!!.tmdbId)
            assertEquals(2, networkHits.get())
            assertTrue(store.uiState.value.tmdbMetadataByKey.values.any { it.tmdbId == 9876 })

            // Person filter matches cast & director cleanly
            store.filterVodByPerson("Jane Doe")
            assertTrue(store.vodMatchesPersonFilter(VodKind.MOVIE, "Space Voyage", "2024"))
            assertFalse(store.vodMatchesPersonFilter(VodKind.MOVIE, "Unrelated Film", "2024"))

            store.filterVodByPerson("Alex Director")
            assertTrue(store.vodMatchesPersonFilter(VodKind.MOVIE, "Space Voyage", "2024"))

            store.filterVodByPerson("")
            assertTrue(store.vodMatchesPersonFilter(VodKind.MOVIE, "Unrelated Film", "2024"))
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun userSyncControllerSaveTestSyncAndRedaction(): Unit = runBlocking {
        val remoteStorage = ConcurrentHashMap<String, String>()
        val failRemote = AtomicBoolean(false)

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (failRemote.get()) {
                throw IOException("Failed connecting to https://webdav.example.com/dav with token davSecret99")
            }
            val key = req.url.encodedPath
            when (req.method) {
                "PROPFIND" -> emptyResponse(req, 207)
                "MKCOL" -> emptyResponse(req, 201)
                "GET" -> {
                    val existing = remoteStorage[key]
                    if (existing == null) emptyResponse(req, 404)
                    else jsonResponse(req, 200, existing)
                }
                "PUT" -> {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    remoteStorage[key] = buf.readUtf8()
                    emptyResponse(req, 201)
                }
                else -> emptyResponse(req, 405)
            }
        }
        val h = createHarness(interceptor = interceptor)
        try {
            val store = h.store

            // Unconfigured -> clean no-op NotConfigured and 0 network calls
            val noop = store.syncNowWithUserRemoteAsync()
            assertEquals(UserSyncResult.NotConfigured, noop)

            val saved = store.saveUserSyncConfig(
                config = UserSyncConfig(
                    enabled = true,
                    backend = UserSyncBackend.WEBDAV,
                    webDavBaseUrl = "https://webdav.example.com/dav",
                    webDavUsername = "davUser",
                ),
                passwordOrToken = "davSecret99",
                passphrase = "correct-horse-battery-passphrase",
            )
            assertTrue(saved)
            assertTrue(store.uiState.value.userSyncStatus.isConfigured)
            assertTrue(store.uiState.value.userSyncStatus.hasPassword)
            assertTrue(store.uiState.value.userSyncStatus.hasPassphrase)
            // Secrets never exposed in UiState
            assertEquals("", store.uiState.value.userSyncConfig.webDavPassword)
            assertEquals("", store.uiState.value.userSyncConfig.syncPassphrase)

            assertTrue(store.testUserSyncConnectionNow())
            assertEquals(true, store.uiState.value.userSyncStatus.testOk)

            // Sync uploads encrypted envelope to WebDAV fake
            val syncRes = store.syncNowWithUserRemoteAsync()
            assertTrue(syncRes is UserSyncResult.Success)
            assertTrue(remoteStorage.values.isNotEmpty())
            assertTrue(store.uiState.value.userSyncStatus.lastSyncEpochMs > 0L)
            assertTrue(store.uiState.value.userSyncStatus.lastSyncSummary.isNotBlank())

            // Error messages redact URLs and secrets
            failRemote.set(true)
            val errRes = store.syncNowWithUserRemoteAsync()
            assertTrue(errRes is UserSyncResult.Failed)
            val displayedErr = store.uiState.value.userSyncStatus.lastSyncError.orEmpty()
            assertTrue(displayedErr.isNotBlank())
            assertFalse(displayedErr.contains("webdav.example.com"))
            assertFalse(displayedErr.contains("davSecret99"))
            assertFalse(displayedErr.contains("correct-horse-battery-passphrase"))
        } finally {
            h.cleanup()
        }
    }
}
