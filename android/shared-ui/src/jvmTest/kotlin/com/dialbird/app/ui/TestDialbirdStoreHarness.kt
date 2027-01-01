package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.ProvideAppResourceLocale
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
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.StorePlatformHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Shared stub [PlaybackEngine] for JVM Compose UI tests (P3-09). */
internal class RecordingStubPlaybackEngine(
    private val markFirstFrameRendered: Boolean = false,
    private val maxMultiViewSlots: Int = 2,
) : PlaybackEngine {
    val openedChannelIds = CopyOnWriteArrayList<String>()
    val openedConfigs = CopyOnWriteArrayList<SlotPlaybackConfig>()
    val openedUrls = CopyOnWriteArrayList<String>()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    /** Publish the player error before the corresponding preview-release callback arrives. */
    fun reportSlotError(slotId: Int) {
        _slots.update { slots ->
            val current = slots.getValue(slotId)
            slots + (slotId to current.copy(status = SlotPlaybackStatus.ERROR, isPlaying = false))
        }
    }

    fun notifyPlaybackListeners(event: PlaybackEngineListener.() -> Unit) {
        listeners.forEach(event)
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            openedChannelIds.add(config.channelId)
            openedConfigs.add(config)
            openedUrls.add(request.url)
            _slots.update { cur ->
                cur + (
                    slotId to PlayerSlotState(
                        slotId = slotId,
                        channelId = config.channelId,
                        isLive = config.isLive,
                        isMultiView = config.isMultiView,
                        status = SlotPlaybackStatus.READY,
                        playWhenReady = config.playWhenReady,
                        isPlaying = config.playWhenReady,
                        firstFrameRendered = markFirstFrameRendered,
                    )
                    )
            }
        }

        override fun play() {}
        override fun pause() {}
        override fun seekTo(positionMs: Long) {}
        override fun stop() {}
        override fun setVolume(volume: Float) {}
        override fun setPlaybackSpeed(speed: Float) {}
        override fun setAudioDelayMs(delayMs: Long) {}
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}
        override fun selectTrack(type: TrackType, trackId: String?) {}
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
    }

    override fun releaseSlot(slotId: Int) {
        _slots.update { it - slotId }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = false
    override fun recommendedMaxMultiViewSlots(): Int = maxMultiViewSlots
    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }
}

private val NoOpTestPlatformUi: PlatformUiBridge = object : PlatformUiBridge {}

/** Shared Compose test wrapper providing theme, TV mode, platform bridge, and back host (UI-03). */
@Composable
internal fun DialbirdUiTestHost(
    isTv: Boolean = false,
    palette: DialbirdPalette = CinemaGlassDarkPalette,
    locale: Locale? = Locale.ENGLISH,
    platformUi: PlatformUiBridge = NoOpTestPlatformUi,
    withBackHost: Boolean = true,
    withResourceLocale: Boolean = false,
    extraLocals: List<ProvidedValue<*>> = emptyList(),
    content: @Composable () -> Unit,
) {
    val themed: @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalIsTvDevice provides isTv,
            LocalDialbirdPlatformUi provides platformUi,
        ) {
            val resolvedLocale = locale ?: rememberActiveDialbirdLocale()
            DialbirdAppTheme(palette = palette, locale = resolvedLocale) {
                val inner: @Composable () -> Unit = {
                    if (withBackHost) {
                        ProvidePlatformBackHost(content = content)
                    } else {
                        content()
                    }
                }
                if (extraLocals.isNotEmpty()) {
                    CompositionLocalProvider(*extraLocals.toTypedArray(), content = inner)
                } else {
                    inner()
                }
            }
        }
    }
    if (withResourceLocale) {
        ProvideAppResourceLocale(locale ?: Locale.getDefault(), content = themed)
    } else {
        themed()
    }
}

/** Shared Compose UI test entrypoint wrapping [setContent] in [DialbirdUiTestHost] (UI-03). */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.setDialbirdContent(
    isTv: Boolean = false,
    palette: DialbirdPalette = CinemaGlassDarkPalette,
    locale: Locale? = Locale.ENGLISH,
    platformUi: PlatformUiBridge = NoOpTestPlatformUi,
    withBackHost: Boolean = true,
    withResourceLocale: Boolean = false,
    extraLocals: List<ProvidedValue<*>> = emptyList(),
    content: @Composable () -> Unit,
) {
    setContent {
        DialbirdUiTestHost(
            isTv = isTv,
            palette = palette,
            locale = locale,
            platformUi = platformUi,
            withBackHost = withBackHost,
            withResourceLocale = withResourceLocale,
            extraLocals = extraLocals,
            content = content,
        )
    }
}

internal class TestDialbirdStoreSession(
    val store: DialbirdStore,
    val db: DialbirdDatabase,
    val prefs: InMemoryPreferencesStore,
    val secretStore: InMemorySecretStore,
    val playbackEngine: PlaybackEngine,
    private val cleanup: () -> Unit,
) : AutoCloseable {
    override fun close() = cleanup()
}

/** Opens an isolated JVM [DialbirdStore] + Room test environment owned by the returned session (UI-01). */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun openTestDialbirdStore(
    channels: List<ChannelEntity> = emptyList(),
    favorites: List<String> = emptyList(),
    sourceId: String = "src-ui",
    sourceName: String = "Main IPTV",
    seedDefaultSource: Boolean = true,
    isTvDevice: Boolean? = null,
    initialSection: NavSection? = null,
    startForeground: Boolean = false,
    markFirstFrameRendered: Boolean = false,
    maxMultiViewSlots: Int = 2,
    threadName: String = "dialbird-test-main",
    tempDirPrefix: String = "dialbird-ui-test-",
    secretStore: InMemorySecretStore = InMemorySecretStore(),
    playbackEngine: PlaybackEngine? = null,
    dvrPlatformFactory: ((InMemoryPreferencesStore) -> DvrPlatform)? = null,
    seedDb: (suspend (DialbirdDatabase) -> Unit)? = null,
    configurePrefs: (InMemoryPreferencesStore) -> Unit = {},
    configureParental: (ParentalControls) -> Unit = {},
    waitForCatalog: Boolean = true,
): TestDialbirdStoreSession {
    val originalLocale = Locale.getDefault()
    val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, threadName) }
    val mainDispatcher = mainExecutor.asCoroutineDispatcher()
    var mainSet = false
    var tempDir: File? = null
    var db: DialbirdDatabase? = null
    var parentScope: CoroutineScope? = null
    var store: DialbirdStore? = null
    fun cleanup() {
        runCatching { store?.onCleared() }
        runCatching {
            runBlocking {
                withContext(NonCancellable) {
                    parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                }
            }
        }
        runCatching { db?.close() }
        if (mainSet) {
            runCatching { Dispatchers.resetMain() }
        }
        runCatching { mainExecutor.shutdownNow() }
        runCatching { tempDir?.deleteRecursively() }
        Locale.setDefault(originalLocale)
    }
    try {
        Locale.setDefault(Locale.ENGLISH)
        Dispatchers.setMain(mainDispatcher)
        mainSet = true
        val createdDir = Files.createTempDirectory(tempDirPrefix).toFile().also { tempDir = it }
        val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
        val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
        runBlocking {
            if (seedDefaultSource) {
                openedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = sourceId,
                        name = sourceName,
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        maxConnections = maxMultiViewSlots,
                        enabled = true,
                    ),
                )
            }
            if (channels.isNotEmpty()) {
                openedDb.channelDao().insertBatch(channels)
            }
            favorites.forEachIndexed { idx, id ->
                openedDb.favoriteDao().upsert(
                    FavoriteChannelEntity(
                        channelId = id,
                        addedEpochSec = 1_700_000_000L + idx,
                        sortOrder = idx,
                    ),
                )
            }
            seedDb?.invoke(openedDb)
        }
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
            configurePrefs(this)
        }
        val parental = ParentalControls(prefs).apply(configureParental)
        val engine = playbackEngine ?: RecordingStubPlaybackEngine(markFirstFrameRendered, maxMultiViewSlots)
        val noOpEspn = EspnFetcher { _, _, _, _, _ ->
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )
        }
        val platformHost: StorePlatformHost = if (isTvDevice == null) {
            JvmStorePlatformHost()
        } else {
            object : StorePlatformHost {
                override fun isTvDevice(): Boolean = isTvDevice
            }
        }
        val createdStore = DialbirdStore(
            parentScope = activeScope,
            prefs = prefs,
            parental = parental,
            secretStore = secretStore,
            dbProvider = { openedDb },
            playbackEngine = engine,
            storePlatform = platformHost,
            dvrPlatform = dvrPlatformFactory?.invoke(prefs),
            espnFetcher = noOpEspn,
            mainImmediate = mainDispatcher,
        )
        store = createdStore
        if (waitForCatalog) {
            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { st ->
                        st.hasLoadedCatalog && st.visibleChannels.size >= channels.size
                    }
                }
            }
        }
        if (startForeground) createdStore.onForegroundStart()
        if (initialSection != null) createdStore.selectSection(initialSection)
        return TestDialbirdStoreSession(
            store = createdStore,
            db = openedDb,
            prefs = prefs,
            secretStore = secretStore,
            playbackEngine = engine,
            cleanup = ::cleanup,
        )
    } catch (t: Throwable) {
        cleanup()
        throw t
    }
}

/** Shared JVM [DialbirdStore] + Room test environment harness (P3-09). */
internal fun withTestDialbirdStore(
    channels: List<ChannelEntity> = emptyList(),
    favorites: List<String> = emptyList(),
    sourceId: String = "src-ui",
    sourceName: String = "Main IPTV",
    seedDefaultSource: Boolean = true,
    isTvDevice: Boolean? = null,
    initialSection: NavSection? = null,
    startForeground: Boolean = false,
    markFirstFrameRendered: Boolean = false,
    maxMultiViewSlots: Int = 2,
    threadName: String = "dialbird-test-main",
    tempDirPrefix: String = "dialbird-ui-test-",
    secretStore: InMemorySecretStore = InMemorySecretStore(),
    dvrPlatformFactory: ((InMemoryPreferencesStore) -> DvrPlatform)? = null,
    seedDb: (suspend (DialbirdDatabase) -> Unit)? = null,
    configurePrefs: (InMemoryPreferencesStore) -> Unit = {},
    configureParental: (ParentalControls) -> Unit = {},
    waitForCatalog: Boolean = true,
    block: (store: DialbirdStore, engine: RecordingStubPlaybackEngine) -> Unit,
) {
    openTestDialbirdStore(
        channels = channels,
        favorites = favorites,
        sourceId = sourceId,
        sourceName = sourceName,
        seedDefaultSource = seedDefaultSource,
        isTvDevice = isTvDevice,
        initialSection = initialSection,
        startForeground = startForeground,
        markFirstFrameRendered = markFirstFrameRendered,
        maxMultiViewSlots = maxMultiViewSlots,
        threadName = threadName,
        tempDirPrefix = tempDirPrefix,
        secretStore = secretStore,
        dvrPlatformFactory = dvrPlatformFactory,
        seedDb = seedDb,
        configurePrefs = configurePrefs,
        configureParental = configureParental,
        waitForCatalog = waitForCatalog,
    ).use { session ->
        block(session.store, session.playbackEngine as RecordingStubPlaybackEngine)
    }
}
