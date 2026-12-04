package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.CountryFilterMode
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
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class DialbirdStoreJvmTest {

    data class OpenedSlotCall(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    )

    private class FakePlaybackEngine : PlaybackEngine {
        val openedCalls = CopyOnWriteArrayList<OpenedSlotCall>()
        val releasedSlots = CopyOnWriteArrayList<Int>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = HashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.getOrPut(slotId) { FakeSlotHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            releasedSlots.add(slotId)
            _slots.update { it - slotId }
            listeners.forEach { it.onPoolChanged() }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = false

        override fun recommendedMaxMultiViewSlots(): Int = 2

        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }

        private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedCalls.add(OpenedSlotCall(slotId, request, config))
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
                            currentStreamUrl = request.url,
                            hasMediaItem = true,
                            hasMediaSession = config.enableMediaSession,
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
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = true, isPlaying = true))
                }
                listeners.forEach { it.onPlaybackActivityChanged() }
            }

            override fun pause() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = false, isPlaying = false))
                }
                listeners.forEach { it.onPlaybackActivityChanged() }
            }

            override fun seekTo(positionMs: Long) {}
            override fun stop() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(playWhenReady = false, isPlaying = false, status = SlotPlaybackStatus.IDLE))
                }
                listeners.forEach { it.onPlaybackActivityChanged() }
            }

            override fun setVolume(volume: Float) {}
            override fun setPlaybackSpeed(speed: Float) {}
            override fun setAudioDelayMs(delayMs: Long) {}
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}
            override fun selectTrack(type: TrackType, trackId: String?) {}
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }
    }

    @Test
    fun initializesUpdatesStateAndOpensSlotOnPureJvm() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-store-jvm-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("dialbird-store-jvm-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val fakeEngine = FakePlaybackEngine()
        var store: DialbirdStore? = null
        try {
            val source = PlaylistSourceEntity(
                id = "src-1",
                name = "Test Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
                enabled = true,
            )
            val channel = ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-1",
                streamRef = "https://example.invalid/live/ch1.m3u8",
                title = "Example Channel HD",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(channel))

            val prefs = InMemoryPreferencesStore()
            val secretStore = InMemorySecretStore()
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = emptyList(),
                    scoresStale = false,
                    lastSuccessEpochSec = 0.0,
                )
            }
            val createdStore = DialbirdStore(
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = fakeEngine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore

            assertFalse(createdStore.uiState.value.isTvDevice)
            assertEquals(NavSection.TV_GUIDE, createdStore.uiState.value.activeSection)

            withTimeout(10_000) {
                createdStore.uiState.first { st ->
                    st.sources.any { it.id == "src-1" && it.enabled } &&
                        st.allEnabledChannels.any { it.channelId == "ch-1" }
                }
            }

            createdStore.setCountryFilterMode(CountryFilterMode.EXCLUDE_SELECTED)
            assertEquals(CountryFilterMode.EXCLUDE_SELECTED, createdStore.uiState.value.countryFilterMode)

            createdStore.setDefaultUserAgent("DialbirdDesktop/1.0")
            assertEquals("DialbirdDesktop/1.0", createdStore.uiState.value.defaultUserAgent)

            createdStore.selectSection(NavSection.SETTINGS)
            assertEquals(NavSection.SETTINGS, createdStore.uiState.value.activeSection)

            createdStore.selectSection(NavSection.TV_GUIDE)
            assertEquals(NavSection.TV_GUIDE, createdStore.uiState.value.activeSection)

            createdStore.onForegroundStart()
            assertTrue(createdStore.isHostForeground)

            createdStore.openChannelInSinglePlayer(channel)
            withTimeout(10_000) {
                createdStore.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-1" }
            }
            withTimeout(10_000) {
                while (fakeEngine.openedCalls.isEmpty()) {
                    kotlinx.coroutines.delay(20L)
                }
            }

            val call = fakeEngine.openedCalls.first()
            assertEquals(0, call.slotId)
            assertEquals("ch-1", call.config.channelId)
            assertTrue(call.config.isLive)
            assertEquals("https://example.invalid/live/ch1.m3u8", call.request.url)
            assertEquals("DialbirdDesktop/1.0", call.request.userAgent)
            assertTrue(createdStore.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertEquals("ch-1", createdStore.uiState.value.singlePlayer.activeChannelId)
        } finally {
            store?.onCleared()
            parentScope.cancel()
            db.close()
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
