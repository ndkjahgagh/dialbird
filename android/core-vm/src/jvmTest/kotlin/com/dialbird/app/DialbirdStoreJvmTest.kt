package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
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
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val focusedAudioCalls = CopyOnWriteArrayList<Pair<Int, String>>()
        val speedCalls = CopyOnWriteArrayList<Pair<Int, Float>>()
        val openGates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val openGateStarted = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = java.util.concurrent.ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        private val nextPrepGen = java.util.concurrent.atomic.AtomicLong(1L)
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.computeIfAbsent(slotId) { FakeSlotHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            releasedSlots.add(slotId)
            _slots.update { it - slotId }
            listeners.forEach { it.onPoolChanged() }
        }

        override fun setFocusedAudioSlot(slotId: Int) {
            focusedAudioCalls.add(slotId to Thread.currentThread().name)
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = false

        override fun recommendedMaxMultiViewSlots(): Int = 2

        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }

        @Volatile var bytes: Long? = null
        override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? =
            bytes.takeIf { _slots.value[slotId]?.prepGen == prepGen }

        fun emitEnd(slotId: Int) {
            _slots.update { slots ->
                slots + (slotId to slots.getValue(slotId).copy(status = SlotPlaybackStatus.ENDED, isPlaying = false))
            }
            listeners.forEach {
                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ENDED)
                it.onStreamEnded(slotId)
            }
        }

        fun confirmRadio(slotId: Int) {
            _slots.update { it + (slotId to it.getValue(slotId).copy(isRadio = true)) }
        }

        fun emitSlotError(slotId: Int, event: SlotErrorEvent) {
            listeners.forEach { it.onSlotError(slotId, event) }
        }

        fun emitPicture(slotId: Int, url: String) {
            _slots.update { slots ->
                val slot = slots.getValue(slotId)
                if (slot.currentStreamUrl == url) slots + (slotId to slot.copy(firstFrameRendered = true)) else slots
            }
            listeners.forEach { it.onFirstVideoFrame(slotId, url) }
        }

        fun replacePreparation(slotId: Int) {
            _slots.update { slots ->
                val previous = slots.getValue(slotId)
                slots + (slotId to previous.copy(prepGen = previous.prepGen + 1L))
            }
        }

        fun emitStreamUnavailable(slotId: Int, code: PlaybackErrorCode, message: String) {
            listeners.forEach { it.onStreamUnavailable(slotId, code, message) }
        }

        private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openGates[config.channelId]?.let { gate ->
                    openGateStarted[config.channelId]?.complete(Unit)
                    gate.await()
                }
                openedCalls.add(OpenedSlotCall(slotId, request, config))
                val gen = nextPrepGen.getAndIncrement()
                _slots.update { cur ->
                    val prev = cur[slotId]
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
                            formatFlipAttempted = prev?.formatFlipAttempted ?: false,
                            audioExtensionRetryAttempted = prev?.audioExtensionRetryAttempted ?: false,
                            codecRetryAttempted = prev?.codecRetryAttempted ?: false,
                            jellyfinTranscodeFallbackAttempted = prev?.jellyfinTranscodeFallbackAttempted ?: false,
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
            override fun setPlaybackSpeed(speed: Float) {
                speedCalls.add(slotId to speed)
            }
            override fun setAudioDelayMs(delayMs: Long) {}
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {}
            override fun selectTrack(type: TrackType, trackId: String?) {}
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {}
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun markFormatFlipAttempted() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(formatFlipAttempted = true))
                }
            }
            override fun markAudioExtensionRetryAttempted() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(audioExtensionRetryAttempted = true))
                }
            }
            override fun markCodecRetryAttempted() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (slotId to existing.copy(codecRetryAttempted = true))
                }
            }
            override fun resetRetryFlags() {
                _slots.update { cur ->
                    val existing = cur[slotId] ?: return@update cur
                    cur + (
                        slotId to existing.copy(
                            formatFlipAttempted = false,
                            audioExtensionRetryAttempted = false,
                            codecRetryAttempted = false,
                            jellyfinTranscodeFallbackAttempted = false,
                        )
                    )
                }
            }
        }
    }

    @Test
    fun initializesUpdatesStateAndOpensSlotOnPureJvm() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-store-jvm-main").apply { isDaemon = true }
        }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        var primaryFailure: Throwable? = null
        try {
            Dispatchers.setMain(mainDispatcher)
            val dir = Files.createTempDirectory("dialbird-store-jvm-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val fakeEngine = FakePlaybackEngine()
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
            openedDb.playlistSourceDao().upsert(source)
            openedDb.channelDao().insertBatch(listOf(channel))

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
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { openedDb },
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
            assertTrue(awaitCondition(10_000L) { fakeEngine.openedCalls.isNotEmpty() })

            val call = fakeEngine.openedCalls.first()
            assertEquals(0, call.slotId)
            assertEquals("ch-1", call.config.channelId)
            assertTrue(call.config.isLive)
            assertEquals("https://example.invalid/live/ch1.m3u8", call.request.url)
            assertEquals("DialbirdDesktop/1.0", call.request.userAgent)
            assertTrue(createdStore.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertEquals("ch-1", createdStore.uiState.value.singlePlayer.activeChannelId)
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            var teardownFailure: Throwable? = null
            try {
                val curDb = db
                val curScope = parentScope
                if (curDb != null && curScope != null) {
                    closeDatabaseAfterWork(
                        scope = curScope,
                        db = curDb,
                        store = store,
                        onBeforeJoin = { withContext(mainDispatcher) { store?.onCleared() } },
                    )
                } else {
                    withContext(NonCancellable) {
                        withContext(mainDispatcher) { store?.onCleared() }
                        parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                        store?.awaitDetachedShutdownWork()
                    }
                    db?.close()
                }
            } catch (t: Throwable) {
                teardownFailure = t
            } finally {
                Dispatchers.resetMain()
                mainExecutor.shutdownNow()
                runCatching { tempDir?.deleteRecursively() }
            }
            if (teardownFailure != null) {
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(teardownFailure) else throw teardownFailure
            }
        }
    }

    private fun withStoreTestEnv(
        channels: List<ChannelEntity> = listOf(
            ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-1",
                streamRef = "https://example.invalid/live/demo/tok/101.ts",
                title = "Example Channel HD",
                visibility = "visible",
                bucket = "Sports",
            ),
        ),
        maxConnections: Int = 4,
        includeSportsReplayVod: Boolean = false,
        isTvDevice: Boolean = false,
        prePopulatePrefs: (InMemoryPreferencesStore) -> Unit = {},
        block: suspend (
            store: DialbirdStore,
            engine: FakePlaybackEngine,
            db: DialbirdDatabase,
            prefs: InMemoryPreferencesStore,
            parentScope: CoroutineScope,
        ) -> Unit,
    ) = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-store-jvm-main").apply { isDaemon = true }
        }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        var primaryFailure: Throwable? = null
        try {
            Dispatchers.setMain(mainDispatcher)
            val dir = Files.createTempDirectory("dialbird-store-jvm-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val fakeEngine = FakePlaybackEngine()
            val source = PlaylistSourceEntity(
                id = "src-1",
                name = "Test Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = maxConnections,
                includeSportsReplayVod = includeSportsReplayVod,
                enabled = true,
            )
            openedDb.playlistSourceDao().upsert(source)
            if (channels.isNotEmpty()) {
                openedDb.channelDao().insertBatch(channels)
            }
            val prefs = InMemoryPreferencesStore()
            prePopulatePrefs(prefs)
            val secretStore = InMemorySecretStore()
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(emptyMap(), emptyMap(), emptyList(), false, 0.0)
            }
            val tvMode = isTvDevice
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secretStore,
                dbProvider = { openedDb },
                playbackEngine = fakeEngine,
                storePlatform = object : StorePlatformHost {
                    override fun isTvDevice(): Boolean = tvMode
                },
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore
            withTimeout(10_000) {
                createdStore.uiState.first { st ->
                    st.hasLoadedCatalog &&
                        st.sources.any { it.id == "src-1" && it.enabled } &&
                        (channels.isEmpty() || st.allEnabledChannels.size >= channels.size)
                }
            }
            if (maxConnections >= 2 && channels.size >= 2) {
                withTimeout(10_000) {
                    createdStore.uiState.first { it.multiViewBudget.isMultiViewSupported }
                }
            }
            createdStore.onForegroundStart()
            block(createdStore, fakeEngine, openedDb, prefs, activeScope)
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            var teardownFailure: Throwable? = null
            try {
                val curDb = db
                val curScope = parentScope
                if (curDb != null && curScope != null) {
                    closeDatabaseAfterWork(
                        scope = curScope,
                        db = curDb,
                        store = store,
                        onBeforeJoin = { withContext(mainDispatcher) { store?.onCleared() } },
                    )
                } else {
                    withContext(NonCancellable) {
                        withContext(mainDispatcher) { store?.onCleared() }
                        parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                        store?.awaitDetachedShutdownWork()
                    }
                    db?.close()
                }
            } catch (t: Throwable) {
                teardownFailure = t
            } finally {
                Dispatchers.resetMain()
                mainExecutor.shutdownNow()
                runCatching { tempDir?.deleteRecursively() }
            }
            if (teardownFailure != null) {
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(teardownFailure) else throw teardownFailure
            }
        }
    }

    /**
     * D-16: desktop hide-to-tray decides live audio only through shouldContinueBackgroundLiveAudio (Background Live
     * Audio toggle + parental lock) and never runs the full onBackgroundStop teardown; showing the window resumes.
     */
    @Test
    fun v343_desktopTrayHideHonorsBackgroundLiveAudioAndParentalLock() {
        withStoreTestEnv { store, engine, _, _, _ ->
            suspend fun awaitPlaying() = withTimeout(10_000) {
                while (engine.slots.value[0]?.playWhenReady != true || !store.uiState.value.singlePlayer.isSinglePlayerOpen) {
                    kotlinx.coroutines.delay(20L)
                }
            }
            val ch = store.uiState.value.allEnabledChannels.first()
            withContext(Dispatchers.Main) { store.openChannelInSinglePlayer(ch) }
            awaitPlaying()

            // Background Live Audio OFF (default): the live stream is stopped while hidden.
            assertFalse(store.uiState.value.bgAudioEnabled)
            assertFalse(withContext(Dispatchers.Main) { store.onHostWindowHiddenToTray() })
            assertEquals(SlotPlaybackStatus.IDLE, engine.slots.value[0]?.status)
            assertEquals(false, engine.slots.value[0]?.playWhenReady)
            // Not the Android background teardown: still "foreground" (reminders, LAN onboarding, sync keep running).
            assertTrue(store.isHostForeground)
            assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)

            val opensBeforeShow = engine.openedCalls.size
            withContext(Dispatchers.Main) { store.onHostWindowShownFromTray() }
            withTimeout(10_000) {
                while (engine.openedCalls.size == opensBeforeShow) kotlinx.coroutines.delay(20L)
            }
            awaitPlaying()

            // Background Live Audio ON: live audio keeps playing in the tray.
            withContext(Dispatchers.Main) { store.setBgAudioEnabled(true) }
            assertTrue(withContext(Dispatchers.Main) { store.onHostWindowHiddenToTray() })
            assertEquals(true, engine.slots.value[0]?.playWhenReady)
            withContext(Dispatchers.Main) { store.onHostWindowShownFromTray() }
            assertEquals(true, engine.slots.value[0]?.playWhenReady)

            // Parental controls unlocked: hiding re-locks them and stops playback even with the toggle on.
            assertNull(withContext(Dispatchers.Main) { store.submitParentPin("2468", create = true) })
            assertTrue(store.uiState.value.parent.unlocked)
            assertFalse(withContext(Dispatchers.Main) { store.onHostWindowHiddenToTray() })
            assertFalse(store.uiState.value.parent.unlocked)
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            withContext(Dispatchers.Main) { store.onHostWindowShownFromTray() }
        }
    }

    /**
     * D-20: minimizing the desktop window or locking the Windows session re-locks Parental Controls and Kids
     * settings, keeps playback the locked rules still allow and stops restricted playback.
     */
    @Test
    fun v343_desktopHostDeactivationRelocksWithoutStoppingAllowedPlayback() {
        val allowed = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible", bucket = "Sports")
        val locked = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible", bucket = "Locked")
        withStoreTestEnv(channels = listOf(allowed, locked)) { store, engine, _, _, _ ->
            suspend fun awaitPlaying(channelId: String) = withTimeout(10_000) {
                while (engine.slots.value[0]?.channelId != channelId || engine.slots.value[0]?.playWhenReady != true ||
                    store.uiState.value.singlePlayer.activeChannelId != channelId
                ) {
                    kotlinx.coroutines.delay(20L)
                }
            }
            // Kids-settings unlock is dropped even without a parental PIN.
            assertTrue(store.unlockKidsSettings(null))
            assertTrue(store.uiState.value.kidsSettingsUnlocked)
            withContext(Dispatchers.Main) { store.relockOnHostDeactivated() }
            assertFalse(store.uiState.value.kidsSettingsUnlocked)

            assertNull(withContext(Dispatchers.Main) { store.submitParentPin("2468", create = true) })
            withContext(Dispatchers.Main) {
                store.changeParentRules(store.uiState.value.parent.copy(groups = setOf("Locked")))
            }
            assertTrue(store.unlockKidsSettings(null))

            // Allowed channel: re-locked, still playing.
            val ch1 = withTimeout(10_000) {
                store.uiState.first { it.allEnabledChannels.any { c -> c.channelId == "ch-1" } }
                    .allEnabledChannels.first { it.channelId == "ch-1" }
            }
            withContext(Dispatchers.Main) { store.openChannelInSinglePlayer(ch1) }
            awaitPlaying("ch-1")
            withContext(Dispatchers.Main) { store.relockOnHostDeactivated() }
            assertTrue(store.uiState.value.parent.restricted)
            assertFalse(store.uiState.value.kidsSettingsUnlocked)
            assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertEquals("ch-1", store.uiState.value.singlePlayer.activeChannelId)
            assertEquals(true, engine.slots.value[0]?.playWhenReady)

            // Restricted channel watched while unlocked: re-locking stops it.
            assertNull(withContext(Dispatchers.Main) { store.submitParentPin("2468", create = false) })
            assertTrue(store.uiState.value.parent.unlocked)
            val ch2 = withTimeout(10_000) {
                store.uiState.first { it.allEnabledChannels.any { c -> c.channelId == "ch-2" } }
                    .allEnabledChannels.first { it.channelId == "ch-2" }
            }
            withContext(Dispatchers.Main) { store.openChannelInSinglePlayer(ch2) }
            awaitPlaying("ch-2")
            withContext(Dispatchers.Main) { store.relockOnHostDeactivated() }
            assertTrue(store.uiState.value.parent.restricted)
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            // Not the Android background teardown: the store stays in the foreground.
            assertTrue(store.isHostForeground)
        }
    }

    /** D-44: Block adult content / Maximum rating are exported and restored only through an authorized session. */
    @Test
    fun v343_parentalContentLimitsRoundTripThroughBackupWithRestrictionGuards() {
        withStoreTestEnv { store, _, _, _, _ ->
            // Parental Controls off: nothing to export.
            assertFalse(store.exportBackupJson(includeCredentials = false).contains("parentalContentLimits"))

            assertNull(withContext(Dispatchers.Main) { store.submitParentPin("2468", create = true) })
            withContext(Dispatchers.Main) {
                store.changeParentRules(store.uiState.value.parent.copy(blockAdult = true, maxRating = "PG-13"))
            }
            val backup = store.exportBackupJson(includeCredentials = false)
            assertTrue(backup.contains("parentalContentLimits"))

            withContext(Dispatchers.Main) {
                store.changeParentRules(store.uiState.value.parent.copy(blockAdult = false, maxRating = null))
            }
            store.importBackupJson(backup)
            withTimeout(10_000) {
                store.uiState.first { it.parent.blockAdult && it.parent.maxRating == "PG-13" }
            }
            assertTrue(store.uiState.value.parent.unlocked)

            // Locked: the restore is refused and nothing changes.
            withContext(Dispatchers.Main) {
                store.changeParentRules(store.uiState.value.parent.copy(blockAdult = false, maxRating = "G"))
                store.lockParentalControls()
            }
            assertTrue(runCatching { store.importBackupJson(backup) }.isFailure)
            assertFalse(store.uiState.value.parent.blockAdult)
            assertEquals("G", store.uiState.value.parent.maxRating)
        }
    }

    @Test
    fun handleSlotPlayerErrorMapsHttp456ToProviderBlockedAndLocalizedRefused() {
        withStoreTestEnv { store, engine, _, _, _ ->
            val ch = store.uiState.value.allEnabledChannels.first()
            store.openChannelInSinglePlayer(ch)
            withTimeout(10_000) {
                while (engine.openedCalls.isEmpty()) kotlinx.coroutines.delay(20L)
            }

            // Exhaust circuit breaker hops with HTTP 456 so singlePlayer enters terminal failure state.
            repeat(5) {
                if (store.uiState.value.singlePlayer.errorMessage != null) return@repeat
                val opensBefore = engine.openedCalls.size
                engine.emitSlotError(
                    0,
                    SlotErrorEvent(
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        httpStatusCode = 456,
                    ),
                )
                assertTrue(
                    awaitCondition(5_000L) {
                        engine.openedCalls.size != opensBefore ||
                            store.uiState.value.singlePlayer.errorMessage != null
                    },
                )
            }

            withTimeout(10_000) {
                store.uiState.first { it.singlePlayer.errorMessage != null }
            }
            val sp = store.uiState.value.singlePlayer
            assertEquals(456, sp.lastFailureHttpCode)
            assertEquals("${VmStringKey.ERR_HTTP_REFUSED}", sp.errorMessage)
            val category = PlaybackRecoveryPolicy.classifyFailure(sp.errorCode, sp.lastFailureHttpCode, sp.isDecoderFailure)
            assertEquals(PlaybackFailureCategory.PROVIDER_BLOCKED, category)
            assertEquals(
                PlaybackRecoveryHint.PROVIDER_HTTP_456,
                PlaybackRecoveryPolicy.resolveRecoveryHint(category, sp.lastFailureHttpCode),
            )
        }
    }

    @Test
    fun onStreamUnavailableDispatchesOffThreadCallsOntoMainImmediate() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1, ch2)) { store, engine, _, _, _ ->
            store.selectSection(NavSection.MULTI_VIEW)
            store.assignMultiViewChannels(listOf(ch1, ch2))
            withTimeout(10_000) {
                while (engine.openedCalls.size < 2) kotlinx.coroutines.delay(20L)
            }
            engine.focusedAudioCalls.clear()

            val bgExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "bg-player-callback").apply { isDaemon = true }
            }
            try {
                // Hold Main until a new preparation owns the same tile on the same channel.
                withContext(Dispatchers.Main) {
                    bgExecutor.submit {
                        engine.emitStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "Old stream failed")
                    }.get()
                    engine.replacePreparation(0)
                }
                withContext(Dispatchers.Main) {
                    assertTrue(0 !in store.uiState.value.multiView.tileErrors)
                    assertTrue(engine.focusedAudioCalls.isEmpty())
                }
                bgExecutor.submit {
                    engine.emitStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "Stream failed")
                }.get()
                withTimeout(10_000) {
                    store.uiState.first { 0 in it.multiView.tileErrors }
                }
                val audioCall = withTimeout(10_000) {
                    while (engine.focusedAudioCalls.isEmpty()) kotlinx.coroutines.delay(10L)
                    engine.focusedAudioCalls.last()
                }
                assertEquals(1, audioCall.first)
                assertTrue(
                    "setFocusedAudioSlot must run on mainImmediate, was ${audioCall.second}",
                    audioCall.second.startsWith("dialbird-store-jvm-main"),
                )
            } finally {
                bgExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun confirmedRadioContributesOneRecentAndHealthSampleWithoutAnyVideo() {
        withStoreTestEnv { store, engine, db, _, _ ->
            val channel = store.uiState.value.allEnabledChannels.single()
            withContext(Dispatchers.Main) { store.openChannelInSinglePlayer(channel) }
            withTimeout(10_000) { engine.slots.first { it[0]?.channelId == channel.channelId } }
            assertTrue(db.recentChannelDao().getAllAcrossProfiles().isEmpty())
            withContext(Dispatchers.Main) { engine.confirmRadio(0) }
            val recent = withTimeout(10_000) {
                db.recentChannelDao().observeRecents(profileId = store.uiState.value.activeProfile.id)
                    .first { it.isNotEmpty() }
            }
            assertEquals(channel.channelId, recent.single().channelId)
            withContext(Dispatchers.Main) {
                engine.acquireSlot(0).pause()
                engine.acquireSlot(0).play()
            }
            val health = store.providerHealth.value.getValue(channel.sourceId)
            assertEquals(1, health.samples.size)
            assertEquals(1, health.successes)
            assertEquals(0, health.pictures)
            assertEquals(null, health.medianStartMs)
        }
    }

    @Test
    fun emptyResponseRetriesOneTileWithoutFlippingThenRepeatedTimeoutStopsOnlyThatTile() {
        val channels = (1..2).map {
            ChannelEntity(channelId = "ch-$it", sourceId = "src-1",
                streamRef = "https://example.invalid/live/demo/tok/$it.ts", title = "Ch $it")
        }
        withStoreTestEnv(channels = channels) { store, engine, _, _, _ ->
            withContext(Dispatchers.Main) {
                store.selectSection(NavSection.MULTI_VIEW)
                store.assignMultiViewChannels(channels)
            }
            val slots = withTimeout(10_000) { engine.slots.first { it.size == 2 && it.values.all { slot -> slot.isPlaying } } }
            val layout = store.uiState.value.multiView
            engine.bytes = 0L
            engine.emitSlotError(1, SlotErrorEvent(emptyHttpResponse = true, isUnrecognizedFormat = true))
            withTimeout(5_000) { engine.slots.first { it[1]?.let { st -> st.isPlaying && st.prepGen != slots[1]?.prepGen } == true } }
            assertEquals(slots[1]?.currentStreamUrl, engine.openedCalls.last().request.url)
            engine.emitSlotError(1, SlotErrorEvent(isTransientTransportError = true))
            val failed = withTimeout(5_000) { store.uiState.first { 1 in it.multiView.tileErrors } }.multiView
            assertEquals(slots[0], engine.slots.value[0])
            assertEquals(layout.layout, failed.layout)
            assertEquals(layout.audioPlayingTileIndex, failed.audioPlayingTileIndex)
            assertEquals(layout.focusedTileIndex, failed.focusedTileIndex)
            assertEquals(3, engine.openedCalls.size)
        }
    }

    @Test
    fun cleanEofAfterPictureReloadsOnlyTheEndedTileInFourWayMultiview() {
        val channels = (1..4).map {
            ChannelEntity(channelId = "ch-$it", sourceId = "src-1",
                streamRef = "https://example.invalid/$it.ts", title = "Ch $it")
        }
        withStoreTestEnv(channels = channels) { store, engine, _, _, _ ->
            withContext(Dispatchers.Main) {
                store.setMultiViewDecoderCap(4)
                store.selectSection(NavSection.MULTI_VIEW)
                store.setMultiViewLayout("2x2")
                store.assignMultiViewChannels(channels)
            }
            val before = withTimeout(10_000) {
                engine.slots.first { it.size == 4 && it.values.all { slot -> slot.isPlaying } }
            }
            val lineup = store.uiState.value.multiView
            val index = 2
            val target = before.getValue(index)
            withContext(Dispatchers.Main) {
                engine.emitPicture(index, target.currentStreamUrl)
                engine.emitEnd(index)
            }
            val after = withTimeout(5_000) {
                engine.slots.first { slots ->
                    slots[index]?.let { it.isPlaying && it.prepGen != target.prepGen } == true
                }
            }
            assertEquals(before - index, after - index)
            assertEquals(target.currentStreamUrl, after.getValue(index).currentStreamUrl)
            assertEquals(target.channelId, after.getValue(index).channelId)
            assertEquals(5, engine.openedCalls.size)
            assertEquals(index, engine.openedCalls.last().slotId)
            val current = store.uiState.value.multiView
            assertTrue(current.tileErrors.isEmpty())
            assertEquals(lineup.tileChannels, current.tileChannels)
            assertEquals(lineup.focusedTileIndex, current.focusedTileIndex)
            assertEquals(lineup.audioPlayingTileIndex, current.audioPlayingTileIndex)
        }
    }

    @Test
    fun rapidEmptyEndsTerminateWithoutAnUnboundedReloadLoop() {
        val channels = (1..2).map {
            ChannelEntity(channelId = "ch-$it", sourceId = "src-1",
                streamRef = "https://example.invalid/$it.ts", title = "Ch $it")
        }
        withStoreTestEnv(channels = channels) { store, engine, _, _, _ ->
            withContext(Dispatchers.Main) {
                store.selectSection(NavSection.MULTI_VIEW)
                store.assignMultiViewChannels(channels)
            }
            val slots = withTimeout(10_000) { engine.slots.first { it.size == 2 && it.values.all { slot -> slot.isPlaying } } }
            engine.emitEnd(1)
            withTimeout(5_000) { engine.slots.first { it[1]?.let { st -> st.isPlaying && st.prepGen != slots[1]?.prepGen } == true } }
            engine.emitEnd(1)
            withTimeout(5_000) { store.uiState.first { 1 in it.multiView.tileErrors } }
            assertEquals(slots[0], engine.slots.value[0])
            assertEquals(3, engine.openedCalls.size)
        }
    }

    @Test
    fun liveHistoryRequiresAPictureFromTheCurrentSelection() {
        withStoreTestEnv { store, engine, db, _, _ ->
            val channel = store.uiState.value.allEnabledChannels.single()
            withContext(Dispatchers.Main) { store.openChannelInSinglePlayer(channel) }
            val slot = withTimeout(10_000) {
                engine.slots.first { it[0]?.channelId == channel.channelId }.getValue(0)
            }
            withContext(Dispatchers.Main) { engine.emitPicture(0, "https://example.invalid/old.ts") }
            assertTrue(db.recentChannelDao().getAllAcrossProfiles().isEmpty())
            assertTrue(store.providerHealth.value.isEmpty())
            assertTrue(store.uiState.value.lastChannelId != channel.channelId)
            withContext(Dispatchers.Main) { repeat(2) { engine.emitPicture(0, slot.currentStreamUrl) } }
            val recent = withTimeout(10_000) {
                db.recentChannelDao().observeRecents(profileId = store.uiState.value.activeProfile.id)
                    .first { it.isNotEmpty() }
            }
            assertEquals(channel.channelId, recent.single().channelId)
            assertEquals(channel.channelId, store.uiState.value.lastChannelId)
            assertEquals(1, store.providerHealth.value.getValue(channel.sourceId).pictures)
        }
    }

    @Test
    fun openSlot0FencesStaleSuspendedOpensOnChannelSwitch() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1, ch2)) { store, engine, _, _, _ ->
            val gate1Started = CompletableDeferred<Unit>()
            val gate1 = CompletableDeferred<Unit>()
            engine.openGateStarted["ch-1"] = gate1Started
            engine.openGates["ch-1"] = gate1

            store.openChannelInSinglePlayer(ch1)
            withTimeout(10_000) { gate1Started.await() }
            store.openChannelInSinglePlayer(ch2)

            assertTrue(awaitCondition(10_000L) { engine.openedCalls.any { it.config.channelId == "ch-2" } })
            gate1.complete(Unit)
            // Resume after the stale continuation on the store’s own single-thread executor.
            withContext(Dispatchers.Main) {}

            assertFalse(
                "stale openSlot0 for ch-1 must be cancelled/fenced before calling handle.open",
                engine.openedCalls.any { it.config.channelId == "ch-1" },
            )
            assertEquals("ch-2", store.uiState.value.singlePlayer.activeChannelId)
        }
    }

    @Test
    fun replayTargetGetsBackoffRetryOnFailoverDisposition() {
        withStoreTestEnv(includeSportsReplayVod = true) { store, engine, _, _, _ ->
            val replay = SportsReplayEntity(
                replayId = "rep-1",
                sourceId = "src-1",
                categoryName = "Sports Replays",
                title = "Lakers vs Celtics",
                streamRef = "https://example.invalid/replay/rep1.mp4",
            )
            store.openSportsReplay(replay)
            withTimeout(10_000) {
                while (engine.openedCalls.isEmpty()) kotlinx.coroutines.delay(20L)
            }
            assertEquals(1, engine.openedCalls.size)

            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, httpStatusCode = 500),
            )
            withTimeout(10_000) {
                while (engine.openedCalls.size < 2) kotlinx.coroutines.delay(30L)
            }
            assertEquals("rep-1", engine.openedCalls[1].config.channelId)
        }
    }

    @Test
    fun flippedLiveUrlIsPreservedAcrossReloadAndRateLimitCircuitHold() {
        withStoreTestEnv { store, engine, _, _, _ ->
            val ch = store.uiState.value.allEnabledChannels.first()
            store.openChannelInSinglePlayer(ch)
            withTimeout(10_000) {
                while (engine.openedCalls.isEmpty()) kotlinx.coroutines.delay(20L)
            }
            assertEquals("https://example.invalid/live/demo/tok/101.ts", engine.openedCalls.last().request.url)

            // Unrecognized format triggers .ts -> .m3u8 format flip.
            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, isUnrecognizedFormat = true),
            )
            withTimeout(10_000) {
                while (engine.openedCalls.size < 2) kotlinx.coroutines.delay(20L)
            }
            assertEquals("https://example.invalid/live/demo/tok/101.m3u8", engine.openedCalls[1].request.url)

            // Subsequent BehindLiveWindow reload must preserve the flipped .m3u8 URL.
            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, isBehindLiveWindow = true),
            )
            withTimeout(10_000) {
                while (engine.openedCalls.size < 3) kotlinx.coroutines.delay(30L)
            }
            assertEquals("https://example.invalid/live/demo/tok/101.m3u8", engine.openedCalls[2].request.url)

            // Subsequent HTTP 429 Retry-After: 1 must also hold and preserve the flipped .m3u8 URL.
            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, httpStatusCode = 429, retryAfterHeader = "1"),
            )
            withTimeout(15_000) {
                while (engine.openedCalls.size < 4) kotlinx.coroutines.delay(50L)
            }
            assertEquals("https://example.invalid/live/demo/tok/101.m3u8", engine.openedCalls[3].request.url)
        }
    }

    @Test
    fun multiViewFormatFlipAndRateLimit429ScheduleDelayedRetryAndEmptyTileAddWorks() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/live/demo/tok/101.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/live/demo/tok/102.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1, ch2)) { store, engine, _, _, _ ->
            store.selectSection(NavSection.MULTI_VIEW)
            assertTrue(store.uiState.value.multiView.tileChannels.isEmpty())

            // Choosing a channel from empty Multi-View state assigns it cleanly.
            store.addOrSwapMultiViewTile(0, ch1)
            withTimeout(10_000) {
                while (engine.openedCalls.isEmpty()) kotlinx.coroutines.delay(20L)
            }
            assertEquals(listOf("ch-1"), store.uiState.value.multiView.tileChannels.map { it.channelId })

            // Unrecognized format on tile 0 must rewrite .ts -> .m3u8 via alternateXtreamLiveUrl.
            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, isUnrecognizedFormat = true),
            )
            withTimeout(10_000) {
                while (engine.openedCalls.size < 2) kotlinx.coroutines.delay(20L)
            }
            assertEquals("https://example.invalid/live/demo/tok/101.m3u8", engine.openedCalls[1].request.url)

            // HTTP 429 on tile 0 must schedule delayed retry (preserving .m3u8) instead of immediately marking tile failed.
            engine.emitSlotError(
                0,
                SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, httpStatusCode = 429, retryAfterHeader = "1"),
            )
            withContext(Dispatchers.Main) { kotlinx.coroutines.yield() }
            assertFalse("429 should hold and schedule retry, not markTileFailed", 0 in store.uiState.value.multiView.tileErrors)
            withTimeout(15_000) {
                while (engine.openedCalls.size < 3) kotlinx.coroutines.delay(50L)
            }
            assertEquals("ch-1", engine.openedCalls[2].config.channelId)
            assertEquals("https://example.invalid/live/demo/tok/101.m3u8", engine.openedCalls[2].request.url)
        }
    }

    @Test
    fun parentalControlsGateSportsReplayCategoryAndFavoriteReorderAndOnClearedCancelsControllers() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1, ch2)) { store, _, db, _, _ ->
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-1", addedEpochSec = 100L, sortOrder = 0))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-2", addedEpochSec = 101L, sortOrder = 1))
            assertEquals(null, store.submitParentPin("1234", create = true))
            store.changeParentRules(
                ParentRules(
                    enabled = true,
                    unlocked = true,
                    groups = setOf("Adult"),
                    lockReplays = false,
                ),
            )
            store.lockParentalControls()
            withTimeout(10_000) {
                store.uiState.first { it.parent.restricted }
            }

            // Replay in blocked group "Adult" must be blocked even when lockReplays == false.
            val blockedReplay = SportsReplayEntity(
                replayId = "rep-adult",
                sourceId = "src-1",
                categoryName = "Adult",
                title = "Restricted Replay",
                streamRef = "https://example.invalid/adult.mp4",
            )
            store.openSportsReplay(blockedReplay)
            assertEquals(NavSection.SETTINGS, store.uiState.value.activeSection)
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)

            // moveFavoriteOrder must no-op when restricted.
            val previousJobs = store.jobs.activeTrackedSnapshot().toSet()
            store.moveFavoriteOrder("ch-1", 1)
            (store.jobs.activeTrackedSnapshot() - previousJobs).forEach { it.join() }
            assertEquals(0, db.favoriteDao().getAll().first { it.channelId == "ch-1" }.sortOrder)

            // Verify onCleared cancels sync, dvr, sports, and toasts controllers.
            store.toasts.showToast("Active toast")
            store.onCleared()
            assertEquals(null, store.toastState.value)
        }
    }

    @Test
    fun livePreviewPersistsAcrossGuideListToggleAndChannelSectionsAndResumesOnTvClose() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-1", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1, ch2), isTvDevice = true) { store, engine, _, _, _ ->
            store.finishOnboarding()
            store.onForegroundStart()
            store.setPreviewInGuide(true)

            store.previewChannelInGuide(ch1)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-1" }
                engine.slots.first { it[0]?.channelId == "ch-1" }
            }

            // Switching TV Guide from Grid to List view keeps preview running.
            store.setTvGuideGridMode(false)
            assertFalse(store.uiState.value.tvGuideGridMode)
            assertEquals("ch-1", store.uiState.value.guidePreviewChannelId)
            assertEquals("ch-1", engine.slots.value[0]?.channelId)

            // Navigating to All Channels stops stale guide preview, and new previews work on All Channels.
            store.selectSection(NavSection.ALL_CHANNELS)
            assertEquals(NavSection.ALL_CHANNELS, store.uiState.value.activeSection)
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])
            assertTrue(0 in engine.releasedSlots)
            store.previewChannelInGuide(ch2)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-2" }
                engine.slots.first { it[0]?.channelId == "ch-2" }
            }

            // Explicit user Back/close out of fullscreen Live TV on TV resumes preview in All Channels.
            store.openChannelInSinglePlayer(ch2)
            withTimeout(5_000) { store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-2" } }
            store.closeSinglePlayer(resumeGuidePreview = true)
            withTimeout(5_000) {
                store.uiState.first { !it.singlePlayer.isSinglePlayerOpen && it.guidePreviewChannelId == "ch-2" }
                engine.slots.first { it[0]?.channelId == "ch-2" }
            }

            // Navigating to Favorites works and resumes preview after explicit user fullscreen close as well.
            store.selectSection(NavSection.FAVORITES)
            assertNull(store.uiState.value.guidePreviewChannelId)
            store.previewChannelInGuide(ch1)
            withTimeout(5_000) { store.uiState.first { it.guidePreviewChannelId == "ch-1" } }
            store.openChannelInSinglePlayer(ch1)
            withTimeout(5_000) { store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-1" } }
            store.closeSinglePlayer(resumeGuidePreview = true)
            withTimeout(5_000) {
                store.uiState.first { !it.singlePlayer.isSinglePlayerOpen && it.guidePreviewChannelId == "ch-1" }
                engine.slots.first { it[0]?.channelId == "ch-1" }
            }

            // Switching away from preview-capable tabs stops active preview and releases slot 0.
            store.selectSection(NavSection.SETTINGS)
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun parentalLockAndProfileSwitchDoNotResurrectBlockedPreviewOnTv() {
        val chRestricted = ChannelEntity(
            channelId = "ch-restricted",
            sourceId = "src-1",
            streamRef = "https://example.invalid/restricted.ts",
            title = "Restricted Ch",
            rawGroup = "RestrictedGroup",
            bucket = "RestrictedGroup",
            visibility = "visible",
        )
        val chAllowed = ChannelEntity(
            channelId = "ch-allowed",
            sourceId = "src-1",
            streamRef = "https://example.invalid/allowed.ts",
            title = "Allowed Ch",
            rawGroup = "Family",
            bucket = "Family",
            visibility = "visible",
        )
        withStoreTestEnv(channels = listOf(chRestricted, chAllowed), isTvDevice = true) { store, engine, _, _, _ ->
            store.finishOnboarding()
            store.onForegroundStart()
            withTimeout(10_000) {
                store.uiState.first { it.allEnabledChannels.size >= 2 }
            }
            store.setPreviewInGuide(true)
            assertEquals(null, store.submitParentPin("1234", create = true))
            val kids = store.createProfile(name = "Kids", isKidsProfile = true)

            // 1. Opening a soon-to-be-blocked channel in SinglePlayer and locking Parental Controls must NOT resurrect preview.
            store.openChannelInSinglePlayer(chRestricted)
            withTimeout(10_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-restricted" }
                engine.slots.first { it[0]?.channelId == "ch-restricted" }
            }
            store.changeParentRules(ParentRules(enabled = true, unlocked = true, groups = setOf("RestrictedGroup")))
            store.lockParentalControls()
            withTimeout(10_000) {
                store.uiState.first {
                    !it.singlePlayer.isSinglePlayerOpen &&
                        it.guidePreviewChannelId == null &&
                        it.allEnabledChannels.any { c -> c.channelId == "ch-allowed" }
                }
            }
            assertNull(engine.slots.value[0])

            // 2. Allowed channel under locked Parental Controls STILL resumes preview on explicit user close.
            store.previewChannelInGuide(chAllowed)
            withTimeout(10_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-allowed" }
                engine.slots.first { it[0]?.channelId == "ch-allowed" }
            }
            store.openChannelInSinglePlayer(chAllowed)
            withTimeout(10_000) { store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-allowed" } }
            store.closeSinglePlayer(resumeGuidePreview = true)
            withTimeout(10_000) {
                store.uiState.first { !it.singlePlayer.isSinglePlayerOpen && it.guidePreviewChannelId == "ch-allowed" }
                engine.slots.first { it[0]?.channelId == "ch-allowed" }
            }

            // 3. Switching to a Kids profile while SinglePlayer or preview is active clears preview and releases slot 0.
            store.openChannelInSinglePlayer(chAllowed)
            withTimeout(5_000) { store.uiState.first { it.singlePlayer.isSinglePlayerOpen } }
            assertTrue(store.switchProfile(kids.id))
            withTimeout(5_000) {
                store.uiState.first { it.activeProfile.id == kids.id && !it.singlePlayer.isSinglePlayerOpen && it.guidePreviewChannelId == null }
                engine.slots.first { it[0] == null }
            }
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun programmaticCloseSourceDisableAndDeleteStopSlot0WithoutResumingPreview() {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-1", streamRef = "https://example.invalid/1.ts", title = "Ch 1", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-2", streamRef = "https://example.invalid/2.ts", title = "Ch 2", visibility = "visible")
        withStoreTestEnv(channels = listOf(ch1), isTvDevice = true) { store, engine, db, _, _ ->
            val src2 = PlaylistSourceEntity(
                id = "src-2",
                name = "Second Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 4,
                enabled = true,
            )
            db.channelDao().insertBatch(listOf(ch2))
            db.playlistSourceDao().upsert(src2)
            withTimeout(5_000) {
                store.uiState.first { it.sources.any { s -> s.id == "src-2" && s.enabled } && it.allEnabledChannels.any { c -> c.channelId == "ch-2" } }
            }

            store.finishOnboarding()
            store.onForegroundStart()
            store.setPreviewInGuide(true)

            // Zero-arg closeSinglePlayer() (used by Sleep Timer / Cast / Deep links) must NOT resume preview on TV.
            store.openChannelInSinglePlayer(ch2)
            withTimeout(5_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-2" }
                engine.slots.first { it[0]?.channelId == "ch-2" }
            }
            store.closeSinglePlayer()
            withTimeout(5_000) {
                store.uiState.first { !it.singlePlayer.isSinglePlayerOpen }
                engine.slots.first { it[0] == null }
            }
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])

            // Disabling the previewing source stops slot 0 and clears guidePreviewChannelId.
            store.previewChannelInGuide(ch2)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-2" }
                engine.slots.first { it[0]?.channelId == "ch-2" }
            }
            store.toggleSourceEnabled(src2, false)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == null && it.sources.any { s -> s.id == "src-2" && !s.enabled } }
                engine.slots.first { it[0] == null }
            }
            assertNull(engine.slots.value[0])

            // Re-enabling, previewing again, and deleting src-2 stops slot 0 cleanly.
            store.toggleSourceEnabled(src2, true)
            withTimeout(5_000) { store.uiState.first { it.sources.any { s -> s.id == "src-2" && s.enabled } && it.allEnabledChannels.any { c -> c.channelId == "ch-2" } } }
            val rehydratedCh2 = store.uiState.value.allEnabledChannels.first { it.channelId == "ch-2" }
            store.previewChannelInGuide(rehydratedCh2)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-2" }
                engine.slots.first { it[0]?.channelId == "ch-2" }
            }
            store.deleteSource("src-2")
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == null && it.sources.none { s -> s.id == "src-2" } }
                engine.slots.first { it[0] == null }
            }
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun navigatingAwayAsPreviewIsPublishedCannotReopenSlotZero() {
        withStoreTestEnv(isTvDevice = true) { store, engine, _, _, scope ->
            store.finishOnboarding()
            store.onForegroundStart()
            store.setPreviewInGuide(true)
            store.selectSection(NavSection.TV_GUIDE)
            // Run the observer inline to navigate between state publication and slot dispatch.
            val navigate = scope.launch(Dispatchers.Unconfined) {
                store.uiState.first { it.guidePreviewChannelId == "ch-1" }
                store.selectSection(NavSection.SETTINGS)
            }
            store.previewChannelInGuide(store.uiState.value.allEnabledChannels.first { it.channelId == "ch-1" })
            withTimeout(5_000) { navigate.join() }
            withContext(store.mainImmediate) { /* drain pending slot opens */ }
            assertEquals(NavSection.SETTINGS, store.uiState.value.activeSection)
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertTrue(engine.openedCalls.isEmpty())
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun dehydratedPreviewCancelledBySectionChangeAndEpgSearchBlockedWhenRestricted() {
        val chDehydrated = ChannelEntity(
            channelId = "ch-dehydrated",
            sourceId = "src-1",
            streamRef = "",
            title = "Dehydrated Ch",
            visibility = "visible",
        )
        withStoreTestEnv(channels = listOf(chDehydrated), isTvDevice = true) { store, engine, db, _, _ ->
            store.finishOnboarding()
            store.onForegroundStart()
            store.setPreviewInGuide(true)

            val nowSec = System.currentTimeMillis() / 1000L
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec - 600L,
                        endEpochSec = nowSec + 3_600L,
                        title = "SportsCenter",
                    ),
                ),
            )
            assertEquals(1, store.searchEpgChannels("espn").size)

            // Switch to Kids profile -> searchEpgChannels returns emptyList().
            val defaultProfileId = store.uiState.value.activeProfile.id
            val kids = store.createProfile(name = "Kids", isKidsProfile = true)
            assertTrue(store.switchProfile(kids.id))
            withTimeout(5_000) { store.uiState.first { it.activeProfile.id == kids.id && it.isMutationRestricted } }
            assertTrue(store.searchEpgChannels("espn").isEmpty())

            // Switch back to adult profile and seed a hydrated DB row for ch-dehydrated while raw cache has streamRef = "".
            assertTrue(store.switchProfile(defaultProfileId))
            withTimeout(5_000) { store.uiState.first { it.activeProfile.id == defaultProfileId && !it.isMutationRestricted } }
            db.channelDao().insertBatch(listOf(chDehydrated.copy(streamRef = "https://example.invalid/hydrated.ts")))

            // When not cancelled, dehydrated preview hydrates from DB and starts slot 0.
            store.selectSection(NavSection.TV_GUIDE)
            store.previewChannelInGuide(chDehydrated)
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == "ch-dehydrated" }
                engine.slots.first { it[0]?.channelId == "ch-dehydrated" }
            }
            store.stopGuidePreview()
            withTimeout(5_000) {
                store.uiState.first { it.guidePreviewChannelId == null }
                engine.slots.first { it[0] == null }
            }
            assertNull(engine.slots.value[0])

            // When interrupted immediately by selectSection(SETTINGS), dehydrated preview is cancelled cleanly with nothing playing.
            store.selectSection(NavSection.TV_GUIDE)
            store.previewChannelInGuide(chDehydrated)
            store.selectSection(NavSection.SETTINGS)
            kotlinx.coroutines.delay(100L)
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun legacyDialbirdUserAgentNormalizesOnInitAndMatchesPreset() {
        withStoreTestEnv(
            prePopulatePrefs = { p -> p.edit { putString("default_user_agent", "Dialbird/3.4.0") } },
        ) { store, _, _, prefs, _ ->
            assertEquals(UserAgentPresets.DIALBIRD, store.uiState.value.defaultUserAgent)
            assertEquals("dialbird", UserAgentPresets.matchingPreset("Dialbird/3.4.0")?.id)
            store.setDefaultUserAgent("Dialbird/3.4.0")
            assertEquals(UserAgentPresets.DIALBIRD, prefs.getString("default_user_agent"))
        }
    }

    @Test
    fun restrictedLiveTuneSurvivesConcurrentCatalogRevisionAndStillHonorsCloseOrProfileSwitch() {
        val chAllowed = ChannelEntity(
            channelId = "ch-allowed",
            sourceId = "src-1",
            streamRef = "https://example.invalid/allowed.ts",
            title = "Allowed Ch",
            rawGroup = "Family",
            bucket = "Family",
            visibility = "visible",
        )
        withStoreTestEnv(channels = listOf(chAllowed), isTvDevice = true) { store, engine, db, _, _ ->
            store.finishOnboarding()
            store.onForegroundStart()
            assertEquals(null, store.submitParentPin("1234", create = true))
            val kids = store.createProfile(name = "Kids", isKidsProfile = true)
            store.changeParentRules(ParentRules(enabled = true, unlocked = true, maxRating = "TV-G"))
            store.lockParentalControls()
            withTimeout(10_000) {
                store.uiState.first {
                    it.effectiveParentRules.restricted &&
                        it.allEnabledChannels.any { c -> c.channelId == "ch-allowed" }
                }
            }

            // Trigger an async Room channelPref emission + DB-backed open simultaneously so
            // catalogRevision/channelPrefs updates concurrently while checkLiveTune suspends in allowsCurrentBroadcast.
            db.channelPrefDao().upsert(com.dialbird.app.data.db.ChannelPrefEntity(channelId = "other-ch", hidden = false))
            store.openChannelInSinglePlayer(chAllowed)
            withTimeout(10_000) {
                store.uiState.first { it.singlePlayer.isSinglePlayerOpen && it.singlePlayer.activeChannelId == "ch-allowed" }
                engine.slots.first { it[0]?.channelId == "ch-allowed" }
            }

            // Superseding with closeSinglePlayer() immediately after open still fences checkLiveTune cleanly.
            store.closeSinglePlayer(resumeGuidePreview = false)
            withTimeout(5_000) {
                store.uiState.first { !it.singlePlayer.isSinglePlayerOpen }
                engine.slots.first { it[0] == null }
            }
            store.openChannelInSinglePlayer(chAllowed)
            store.closeSinglePlayer(resumeGuidePreview = false)
            kotlinx.coroutines.delay(100L)
            assertEquals(false, store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertNull(engine.slots.value[0])

            // Superseding with switchProfile() immediately after open also fences checkLiveTune cleanly.
            store.openChannelInSinglePlayer(chAllowed)
            assertTrue(store.switchProfile(kids.id))
            withTimeout(5_000) {
                store.uiState.first { it.activeProfile.id == kids.id }
            }
            kotlinx.coroutines.delay(100L)
            assertEquals(false, store.uiState.value.singlePlayer.isSinglePlayerOpen)
            assertNull(engine.slots.value[0])
        }
    }
}
