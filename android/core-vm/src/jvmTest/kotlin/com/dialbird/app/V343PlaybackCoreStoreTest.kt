package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * v3.4.3 regressions for terminal Desktop playback failures (D-25 libmpv init failure, D-26 unsupported DRM):
 * the store must surface a specific localized message and must not burn retries/failover on them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class V343PlaybackCoreStoreTest {
    private val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-v343-playback-main").apply { isDaemon = true }
    }
    private val testDispatcher = mainExecutor.asCoroutineDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        runCatching { testDispatcher.close() }
        mainExecutor.shutdownNow()
    }

    private fun noOpEspnFetcher(): EspnFetcher = EspnFetcher { _, _, _, _, _ ->
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    @Test
    fun drmUnsupportedSlotErrorShowsLocalizedDrmMessageWithoutRetryOrFailover() =
        assertTerminalSlotError(
            SlotErrorEvent(isDrmUnsupported = true),
            VmStringKey.ERR_DRM_UNSUPPORTED,
            expectedCode = PlaybackErrorCode.UNSUPPORTED,
        )

    @Test
    fun engineUnavailableSlotErrorShowsLocalizedEngineMessageWithoutRetryOrFailover() =
        assertTerminalSlotError(
            SlotErrorEvent(isEngineUnavailable = true, isEngineLibraryUnavailable = true),
            VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE,
            expectedCode = PlaybackErrorCode.UNSUPPORTED,
        )

    // A transient per-instance init failure (render-context timeout) is still a terminal per-slot error, but it
    // must not raise the persistent "engine unavailable" banner: libmpv itself loaded fine.
    @Test
    fun transientEngineInitFailureIsTerminalButDoesNotRaiseThePersistentEngineBanner() =
        assertTerminalSlotError(
            SlotErrorEvent(isEngineUnavailable = true),
            VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE,
            expectedCode = PlaybackErrorCode.UNSUPPORTED,
        )

    // D-54: a Desktop proxy origin/zone policy block is a terminal transport block with its own message,
    // not a provider "refused (403)" and not the HTTPS-downgrade hint.
    @Test
    fun proxyPolicyBlockedSlotErrorShowsLocalizedBlockedMessageWithoutRetryOrFailover() =
        assertTerminalSlotError(
            SlotErrorEvent(
                errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
                transportErrorMessage = "",
                isBlockedByNetworkPolicy = true,
            ),
            VmStringKey.ERR_STREAM_TARGET_BLOCKED,
            expectedCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            failsAfterOpenCommitted = true,
        )

    @Test
    fun blankTransportErrorWithoutPolicyFlagKeepsHttpsStreamMessage() =
        assertTerminalSlotError(
            SlotErrorEvent(errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED, transportErrorMessage = ""),
            VmStringKey.ERR_PROVIDER_HTTPS_STREAM,
            expectedCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            failsAfterOpenCommitted = true,
        )

    private fun assertTerminalSlotError(
        event: SlotErrorEvent,
        expectedKey: VmStringKey,
        expectedCode: PlaybackErrorCode,
        // true: the failure arrives from END_FILE after the open committed playWhenReady (proxied stream errors).
        failsAfterOpenCommitted: Boolean = false,
    ) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-v343-terminal-error-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        val parentScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val offlineClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw java.io.IOException("Offline test") }.build()
        var store: DialbirdStore? = null
        val openedUrls = CopyOnWriteArrayList<String>()
        val stopCount = AtomicInteger(0)
        val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        val engine = object : PlaybackEngine {
            val backingSlots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override val slots: StateFlow<Map<Int, PlayerSlotState>> get() = backingSlots
            val prepCounter = AtomicLong(0L)

            override fun addListener(listener: PlaybackEngineListener) {
                listeners.add(listener)
            }

            override fun removeListener(listener: PlaybackEngineListener) {
                listeners.remove(listener)
            }

            override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                    openedUrls.add(request.url)
                    val gen = prepCounter.incrementAndGet()
                    // Mirrors LibMpvPlaybackEngine.emitOpenError: the failure is recorded before any
                    // playWhenReady state is committed for the new open.
                    backingSlots.update { cur ->
                        cur + (
                            slotId to PlayerSlotState(
                                slotId = slotId,
                                channelId = config.channelId,
                                status = SlotPlaybackStatus.ERROR,
                                playWhenReady = failsAfterOpenCommitted,
                                prepGen = gen,
                                currentStreamUrl = request.url,
                            )
                        )
                    }
                }
                override fun play() = Unit
                override fun pause() = Unit
                override fun seekTo(positionMs: Long) = Unit
                override fun stop() {
                    stopCount.incrementAndGet()
                }
                override fun setVolume(volume: Float) = Unit
                override fun setPlaybackSpeed(speed: Float) = Unit
                override fun setAudioDelayMs(delayMs: Long) = Unit
                override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
                override fun selectTrack(type: TrackType, trackId: String?) = Unit
                override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
                override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            }

            override fun releaseSlot(slotId: Int) {
                backingSlots.update { cur -> cur - slotId }
            }
            override fun supportsSoftwareVideoDecoder(): Boolean = true
            override fun recommendedMaxMultiViewSlots(): Int = 4
        }

        try {
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("modules_configured", true)
                    putBoolean("onboarding_completed", true)
                }
            }
            val src = PlaylistSourceEntity(
                id = "src_xt_drm",
                name = "DrmXC",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-drm",
                sourceId = src.id,
                streamRef = "xtream:live:777.ts",
                canonicalKey = "drm_ch",
                title = "DRM Channel",
                rawGroup = "Movies",
                bucket = "Movies",
                visibility = "visible",
                sortOrder = 1,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            val secretStore = InMemorySecretStore().apply {
                setSecrets(
                    src.id,
                    SourceSecrets(
                        xtreamBaseUrl = "https://dns0.example.com",
                        xtreamBackupBaseUrl = "https://dns1.example.com",
                        xtreamUsername = "usr",
                        xtreamPassword = "pwd",
                    ),
                )
            }
            val createdStore = DialbirdStore(
                httpClient = IptvHttpClient(offlineClient),
                parentScope = parentScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = noOpEspnFetcher(),
                mainImmediate = testDispatcher,
            )
            store = createdStore
            withTimeout(10_000) {
                createdStore.uiState.first { it.hasLoadedCatalog && it.visibleChannels.isNotEmpty() }
            }
            withContext(testDispatcher) {
                createdStore.onForegroundStart()
                createdStore.openChannelInSinglePlayer(ch)
            }
            withTimeout(5_000) {
                while (openedUrls.size < 1) delay(50)
            }
            val stopsBeforeError = stopCount.get()
            withContext(testDispatcher) {
                listeners.forEach { it.onSlotError(0, event) }
            }
            val errored = withTimeout(5_000) {
                createdStore.uiState.first { it.singlePlayer.errorMessage != null }
            }
            assertEquals(expectedKey.name, errored.singlePlayer.errorMessage)
            assertEquals(expectedCode, errored.singlePlayer.errorCode)
            if (event.isDrmUnsupported || event.isEngineUnavailable) {
                val category = PlaybackRecoveryPolicy.classifyFailure(errored.singlePlayer.errorCode, null, false)
                assertEquals(PlaybackRecoveryHint.NONE, PlaybackRecoveryPolicy.resolveRecoveryHint(category, null))
            }
            // D-25: an engine-unavailable failure leaves a persistent UI status (banner), not just a timed toast.
            assertEquals(event.isEngineLibraryUnavailable, errored.playerEngineUnavailable)
            if (event.isEngineLibraryUnavailable) {
                withContext(testDispatcher) {
                    listeners.forEach { it.onPlaybackStatusChanged(0, SlotPlaybackStatus.READY) }
                }
                withTimeout(5_000) {
                    createdStore.uiState.first { !it.playerEngineUnavailable }
                }
                // Raised from any slot (e.g. a multi-view tile) and cleared by any slot that reaches READY.
                withContext(testDispatcher) {
                    listeners.forEach { it.onSlotError(1, event) }
                }
                withTimeout(5_000) {
                    createdStore.uiState.first { it.playerEngineUnavailable }
                }
                withContext(testDispatcher) {
                    listeners.forEach { it.onPlaybackStatusChanged(1, SlotPlaybackStatus.READY) }
                }
                withTimeout(5_000) {
                    createdStore.uiState.first { !it.playerEngineUnavailable }
                }
            }
            assertEquals(false, errored.singlePlayer.isBuffering)
            assertEquals(true, stopCount.get() > stopsBeforeError, "terminal error must stop the slot")
            // No failover to the backup DNS or retry of the same URL for a terminal failure.
            withContext(testDispatcher) {}
            assertEquals(
                false,
                createdStore.jobs.isActive(com.dialbird.app.store.SettingsCoordinator.JOB_ERROR_RECOVERY),
                "terminal error must not schedule error recovery",
            )
            createdStore.jobs.get(com.dialbird.app.store.HostLifecycleCoordinator.JOB_OPEN_SLOT0)?.join()
            withContext(testDispatcher) {}
            assertEquals(1, openedUrls.size, "terminal errors must not retry/failover: $openedUrls")
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parentScope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(testDispatcher) { store?.onCleared() } },
                )
            } finally {
                offlineClient.shutdownForTest()
                dir.deleteRecursively()
            }
            Unit
        }
    }
}
