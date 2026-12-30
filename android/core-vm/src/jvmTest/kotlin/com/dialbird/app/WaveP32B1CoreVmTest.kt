package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.core.HostConnectivityGate
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.TvHomeHook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WaveP32B1CoreVmTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class RecordingEngine : PlaybackEngine {
        data class OpenCall(val url: String, val startPositionMs: Long, val isLive: Boolean, val channelId: String)

        val opens = CopyOnWriteArrayList<OpenCall>()
        val seeks = CopyOnWriteArrayList<Long>()
        val stops = AtomicInteger(0)
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots

        @Volatile var simulatedPositionMs: Long = 0L
        @Volatile var simulatedDurationMs: Long = 0L
        @Volatile var zeroPositionOnStop: Boolean = true
        @Volatile var ownsLease: Boolean = true
        private val prepGenCounter = AtomicLong(0L)

        override fun hasSlot(slotId: Int): Boolean = _slots.value.containsKey(slotId)

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                val gen = prepGenCounter.incrementAndGet()
                opens += OpenCall(request.url, config.startPositionMs ?: PlaybackConstants.TIME_UNSET, config.isLive, config.channelId)
                _slots.update { cur ->
                    cur + (slotId to PlayerSlotState(
                        slotId = slotId,
                        channelId = config.channelId,
                        currentStreamUrl = request.url,
                        isLive = config.isLive,
                        isMultiView = config.isMultiView,
                        format = config.forcedFormat,
                        playWhenReady = config.playWhenReady,
                        hasMediaItem = true,
                        status = SlotPlaybackStatus.READY,
                        isPlaying = config.playWhenReady,
                        prepGen = gen,
                        isSeekable = !config.isLive,
                        preferExtensionAudio = config.preferExtensionAudio,
                        backupDnsAttempted = config.backupDnsAttempted,
                    ))
                }
            }
            override fun play() = Unit
            override fun pause() = Unit
            override fun stop() {
                stops.incrementAndGet()
                if (zeroPositionOnStop) simulatedPositionMs = 0L
            }
            override fun stop(clearItems: Boolean) = stop()
            override fun seekTo(positionMs: Long) {
                seeks += positionMs
                simulatedPositionMs = positionMs
            }
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = simulatedPositionMs
            override fun durationMs(): Long? = simulatedDurationMs
            override fun ownsCapacityLease(): Boolean = ownsLease
        }

        fun setSlot0State(transform: (PlayerSlotState) -> PlayerSlotState) {
            _slots.update { cur ->
                val existing = cur[0] ?: return@update cur
                cur + (0 to transform(existing))
            }
        }

        fun emitFirstVideoFrame(slotId: Int = 0) {
            setSlot0State { it.copy(firstFrameRendered = true, isPlaying = true, status = SlotPlaybackStatus.READY) }
            val url = _slots.value[slotId]?.currentStreamUrl.orEmpty()
            listeners.forEach { it.onFirstVideoFrame(slotId, url) }
        }

        override fun releaseSlot(slotId: Int) {
            _slots.update { it - slotId }
        }
        override fun releaseAll() {
            _slots.value = emptyMap()
        }
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) { listeners += listener }
        override fun removeListener(listener: PlaybackEngineListener) { listeners -= listener }
    }

    private fun source(
        id: String,
        name: String = id,
        type: SourceType = SourceType.XTREAM,
        enabled: Boolean = true,
    ) = PlaylistSourceEntity(
        id = id,
        name = name,
        sourceType = type.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        enabled = enabled,
    )

    private fun createStore(
        db: DialbirdDatabase,
        scope: CoroutineScope,
        mainImmediate: CoroutineDispatcher,
        engine: RecordingEngine = RecordingEngine(),
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        secrets: InMemorySecretStore = InMemorySecretStore(),
        storePlatform: StorePlatformHost = JvmStorePlatformHost(),
        tvHomeHook: TvHomeHook? = null,
        sourceSyncPlatform: SourceSyncPlatform? = null,
    ): DialbirdStore = DialbirdStore(
        parentScope = scope,
        prefs = prefs,
        parental = ParentalControls(prefs),
        secretStore = secrets,
        smbSecretStore = secrets,
        jellyfinSecretStore = secrets,
        plexSecretStore = secrets,
        dbProvider = { db },
        playbackEngine = engine,
        storePlatform = storePlatform,
        tvHomeHook = tvHomeHook ?: object : TvHomeHook {
            override val isSupported: Boolean = false
            override fun invalidateCache() = Unit
            override suspend fun syncHomeChannel(
                favoriteChannels: List<ChannelEntity>,
                liveGames: List<GameEventItem>,
                allEnabledChannels: List<ChannelEntity>,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ) = Unit
            override suspend fun publishWatchNext(
                progressItems: List<PlaybackProgressEntity>,
                recordings: List<Recording>,
                allEnabledChannels: List<ChannelEntity>,
                liveReplayIds: Set<String>,
                channelPrefs: Map<String, ChannelPrefEntity>,
                channelsByIdOverride: Map<String, ChannelEntity>?,
                channelsByFeedKey: Map<String, List<ChannelEntity>>?,
                channelsByNormTitle: Map<String, List<ChannelEntity>>?,
                canPublishDownload: (com.dialbird.app.data.db.VodDownloadEntity) -> Boolean,
            ) = Unit
        },
        sourceSyncPlatform = sourceSyncPlatform,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
        mainImmediate = mainImmediate,
        autoStartStartupLoads = false,
    )

    // -------------------------------------------------------------------------
    // M31: Short-EPG fallback skips overlapping rows without duplicating XMLTV
    // -------------------------------------------------------------------------

    @Test
    fun m31_insertNonOverlappingBatch_skipsOverlappingRowsAndInsertsGaps() = runBlocking {
        val db = newInMemoryDb()
        try {
            val dao = db.epgProgramDao()
            val xmltvRow = EpgProgramEntity(
                sourceId = "s1",
                tvgIdLower = "espn.us",
                startEpochSec = 10_000L,
                endEpochSec = 13_600L,
                title = "XMLTV Live Game",
                feedKey = 42L,
            )
            dao.insertBatch(listOf(xmltvRow))

            val overlappingShortEpg = EpgProgramEntity(
                sourceId = "s1",
                tvgIdLower = "espn.us",
                startEpochSec = 10_060L, // slightly shifted start, overlaps xmltvRow
                endEpochSec = 13_660L,
                title = "Short EPG Duplicate",
                feedKey = 0L,
            )
            val nonOverlappingGap = EpgProgramEntity(
                sourceId = "s1",
                tvgIdLower = "espn.us",
                startEpochSec = 13_600L, // starts right when xmltvRow ends
                endEpochSec = 17_200L,
                title = "Next Show",
                feedKey = 0L,
            )
            dao.insertNonOverlappingBatch(listOf(overlappingShortEpg, nonOverlappingGap))
            // Second call with the same batch must still insert nothing
            dao.insertNonOverlappingBatch(listOf(overlappingShortEpg, nonOverlappingGap))

            val all = dao.getOverlappingForChannel("s1", "espn.us", 0L, 20_000L)
            assertEquals(2, all.size)
            assertEquals(setOf("XMLTV Live Game", "Next Show"), all.map { it.title }.toSet())
        } finally {
            db.close()
        }
    }

    // -------------------------------------------------------------------------
    // M32 + M46: Remembered non-live position survives desktop-style stop(0) & retry
    // -------------------------------------------------------------------------

    @Test
    fun m32_m46_rememberedNonLivePosition_preservedAcrossErrorStopAndRetry() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m32")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val now = System.currentTimeMillis() / 1000L
            val engine = RecordingEngine().apply { zeroPositionOnStop = true }
            val secrets = InMemorySecretStore()
            val src = source(id = "s1", type = SourceType.XTREAM)
            secrets.setSecrets(
                src.id,
                SourceSecrets(
                    xtreamBaseUrl = "https://provider.example.com",
                    xtreamUsername = "u",
                    xtreamPassword = "p",
                ),
            )
            val ch = ChannelEntity(
                channelId = "ch-m32",
                sourceId = src.id,
                streamRef = "https://provider.example.com/live/u/p/202.ts",
                tvgId = "sports.epg",
                tvgIdLower = "sports.epg",
                title = "Sports HD",
                rawGroup = "Sports",
                hasCatchup = true,
                catchupDays = 3,
                catchupType = "xc",
            )
            val prog = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "sports.epg",
                startEpochSec = now - 7200L,
                endEpochSec = now - 3600L,
                title = "Big Game Replay",
                feedKey = 202L,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(listOf(prog))

            val created = createStore(db, scope, mainDisp, engine = engine, secrets = secrets).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }

                created.openCatchupProgram(ch, prog, startOver = true)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }

                // Advance to 50:00 (3,000,000 ms), render first frame, then simulate error stop that zeroes engine pos
                engine.simulatedPositionMs = 3_000_000L
                engine.simulatedDurationMs = 7_200_000L
                engine.emitFirstVideoFrame(0)
                created.singlePlayback.captureSlot0NonLivePositionBeforeStop()
                engine.acquireSlot(0).stop(clearItems = false)
                assertEquals(0L, engine.simulatedPositionMs)

                // Retry must reopen at 3,000,000 ms instead of 0:00 (M32/M46)
                created.retryCurrentStream()
                withTimeout(3_000L) { while (engine.opens.size < 2) delay(10L) }
                assertEquals(3_000_000L, engine.opens.last().startPositionMs)

                // Decoder switch after zeroed position must also preserve 3,000,000 ms (M46)
                engine.acquireSlot(0).stop(clearItems = false)
                assertEquals(0L, engine.simulatedPositionMs)
                created.switchSinglePlayerDecoder(VideoDecoderMode.SOFTWARE)
                withTimeout(3_000L) { while (engine.opens.size < 3) delay(10L) }
                assertEquals(3_000_000L, engine.opens.last().startPositionMs)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M33 + M34 + M103: Truncated unknown-duration catchup -> interrupted -> Play reopens at interrupted pos
    // -------------------------------------------------------------------------

    @Test
    fun m33_m34_m103_truncatedUnknownDurationCatchup_preservesProgressAndPlayReopensAtInterruptedPos() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m33")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val now = System.currentTimeMillis() / 1000L
            val engine = RecordingEngine()
            val secrets = InMemorySecretStore()
            val src = source(id = "s1", type = SourceType.XTREAM)
            secrets.setSecrets(
                src.id,
                SourceSecrets(
                    xtreamBaseUrl = "https://provider.example.com",
                    xtreamUsername = "u",
                    xtreamPassword = "p",
                ),
            )
            val ch = ChannelEntity(
                channelId = "ch-cu",
                sourceId = src.id,
                streamRef = "https://provider.example.com/live/u/p/101.ts",
                tvgId = "news.epg",
                tvgIdLower = "news.epg",
                title = "News HD",
                rawGroup = "News",
                hasCatchup = true,
                catchupDays = 3,
                catchupType = "xc",
            )
            val prog = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "news.epg",
                startEpochSec = now - 7200L,
                endEpochSec = now - 3600L, // 60 min (3,600,000 ms) expected length
                title = "Hour News",
                feedKey = 101L,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(listOf(prog))

            val created = createStore(db, scope, mainDisp, engine = engine, secrets = secrets).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }

                created.openCatchupProgram(ch, prog, startOver = true)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }

                // Simulate libmpv unknown duration (0) ending early at 20:00 (1,200,000 ms < 90% of 3,600,000 ms)
                engine.simulatedDurationMs = 0L
                engine.simulatedPositionMs = 1_200_000L
                engine.emitFirstVideoFrame(0)
                engine.setSlot0State { it.copy(status = SlotPlaybackStatus.ENDED, playWhenReady = true, isPlaying = false) }

                created.singlePlayback.handleSlotStreamEnded(0)
                assertNotNull("Interrupted position must be recorded for non-Plex catch-up (M33)", created.singlePlayback.interruptedPosition)
                assertEquals(1_200_000L, created.singlePlayback.interruptedPosition!!.second)
                assertEquals("Up Next countdown must NOT start on truncated catch-up (M34)", 0, created.uiState.value.singlePlayer.upNextCountdownSec)

                // Now simulate pressing Play from ENDED (M103): must reopen target at 1,200,000 ms instead of seekTo(0)
                engine.setSlot0State { it.copy(status = SlotPlaybackStatus.ENDED, playWhenReady = false) }
                val opensBefore = engine.opens.size
                created.resumeSinglePlayerIfPaused()
                withTimeout(3_000L) { while (engine.opens.size <= opensBefore) delay(10L) }
                assertEquals(1_200_000L, engine.opens.last().startPositionMs)
                assertTrue("Should reopen via starter instead of seeking unloaded libmpv handle to 0", engine.seeks.isEmpty())
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M81: Resume index covers >30 items while Continue Watching rail stays capped at 30
    // -------------------------------------------------------------------------

    @Test
    fun m81_resumeIndexCoversBeyond30ItemsWhileContinueWatchingStaysCappedAt30() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m81")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val nowMs = System.currentTimeMillis()
            val rows = (1..35).map { idx ->
                PlaybackProgressEntity(
                    profileId = "default",
                    itemKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod-$idx"),
                    itemType = "iptv_vod",
                    itemId = "vod-$idx",
                    title = "Movie $idx",
                    positionMs = 600_000L + idx * 1_000L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = nowMs - (idx * 60_000L),
                )
            }
            db.playbackProgressDao().upsertAll(rows)

            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                created.catalogProjection.reloadProfileScopedState("default")
                assertEquals(30, created.catalogProjection.rawContinueWatching.size)
                assertEquals(35, created.catalogProjection.allProgressByKey.size)
                val projected = created.catalogProjection.projectWatchProgress(created.uiState.value, created.catalogProjection.allProgressRows)
                assertEquals(30, projected.continueWatching.size)
                assertEquals(35, projected.progressByKey.size)

                // Item #35 is outside the 30 most recent, yet resolveResumablePositionMs & getSavedWatchProgress find it!
                val oldestKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod-35")
                val pos = created.singlePlayback.resolveResumablePositionMs(oldestKey)
                assertTrue("Expected positive resume position for 35th item, got $pos", pos > 0L)
                val saved = created.getSavedWatchProgress("iptv_vod", "vod-35")
                assertNotNull(saved)
                assertEquals("vod-35", saved!!.itemId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M83: Play or seek cancels active Up Next countdown
    // -------------------------------------------------------------------------

    @Test
    fun m83_playAndSeekCancelActiveUpNextCountdown() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m83")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val engine = RecordingEngine()
            val created = createStore(db, scope, mainDisp, engine = engine).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                engine.acquireSlot(0).open(
                    ResolvedPlaybackRequest(url = "https://example.com/ep1.mp4", userAgent = ""),
                    SlotPlaybackConfig(channelId = "ep-1", isLive = false, playWhenReady = false),
                )
                engine.simulatedDurationMs = 1_800_000L
                engine.simulatedPositionMs = 1_790_000L

                created.mutableUiState.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = true,
                            isLiveStream = false,
                            activeChannelId = "ep-1",
                            isPaused = true,
                            upNextCountdownSec = 8,
                            nextEpisodeTitle = "Episode 2",
                        ),
                    )
                }
                created.seekRelativeSinglePlayer(-15_000L)
                assertEquals(0, created.uiState.value.singlePlayer.upNextCountdownSec)

                // Restore countdown and verify seekToSinglePlayer cancels it too
                created.mutableUiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(upNextCountdownSec = 7))
                }
                created.seekToSinglePlayer(1_500_000L)
                assertEquals(0, created.uiState.value.singlePlayer.upNextCountdownSec)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M157: Background live audio reloads on clean EOF instead of stopping immediately
    // -------------------------------------------------------------------------

    @Test
    fun m157_backgroundLiveAudio_reloadsOnCleanEofAndStopsAfterBudgetExhausted() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m157")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val engine = RecordingEngine()
            val src = source(id = "s1", type = SourceType.M3U_PLAYLIST)
            val ch = ChannelEntity(
                channelId = "ch-bg",
                sourceId = src.id,
                streamRef = "https://example.com/live.ts",
                title = "Live Radio",
                rawGroup = "News",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))

            val created = createStore(db, scope, mainDisp, engine = engine).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }

                created.openChannelInSinglePlayer(ch)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }

                // Move to background with live audio active
                created.hostLifecycle.isHostForeground = false
                created.hostLifecycle.backgroundLiveAudioActive = true

                // First clean EOF -> must stay active and schedule a reload (not stop background audio)
                val opensBefore = engine.opens.size
                created.singlePlayback.handleSlotStreamEnded(0)
                assertTrue("Background live audio should stay active after first clean EOF", created.hostLifecycle.backgroundLiveAudioActive)
                assertEquals(1, created.singlePlayback.backgroundLiveAudioReloadCount)
                withTimeout(3_000L) { while (engine.opens.size <= opensBefore) delay(15L) }

                // Once reload budget is exhausted, clean EOF stops background live audio cleanly
                created.singlePlayback.backgroundLiveAudioReloadCount = com.dialbird.app.store.SinglePlaybackRecoveryDelegate.MAX_BG_LIVE_RELOADS
                created.singlePlayback.handleSlotStreamEnded(0)
                assertFalse("Background live audio should stop once reload budget is exhausted", created.hostLifecycle.backgroundLiveAudioActive)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M186: Offline connectivity gate avoids failover & feed poisoning, resumes on restore
    // -------------------------------------------------------------------------

    @Test
    fun m186_offlineNetworkError_waitsWithoutPoisoningFeedHealthAndReopensOnConnectivityRestore() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m186")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val online = AtomicBoolean(true)
            val syncPlatform = object : SourceSyncPlatform by JvmSourceSyncPlatform() {
                override fun hasInternetCapability(): Boolean = online.get()
            }
            val engine = RecordingEngine()
            val src = source(id = "s1", type = SourceType.M3U_PLAYLIST)
            val ch = ChannelEntity(
                channelId = "ch-net",
                sourceId = src.id,
                streamRef = "https://example.com/live.ts",
                title = "News 1",
                rawGroup = "News",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))

            val created = createStore(db, scope, mainDisp, engine = engine, sourceSyncPlatform = syncPlatform).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }

                created.openChannelInSinglePlayer(ch)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }

                // Device goes offline and slot 0 reports a NETWORK error
                online.set(false)
                created.singlePlayback.handleSlotPlayerError(
                    0,
                    SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE),
                )
                assertTrue("Should enter waitingForConnectivitySlot0 while offline", created.singlePlayback.waitingForConnectivitySlot0)
                assertTrue("Feed health must NOT be poisoned while device is offline", created.uiState.value.unhealthyChannelIds.isEmpty())
                assertTrue(created.uiState.value.singlePlayer.isBuffering)

                // Connectivity returns -> reopens exact same channel automatically
                online.set(true)
                val opensBefore = engine.opens.size
                created.onConnectivityRestored()
                withTimeout(3_000L) { while (engine.opens.size <= opensBefore) delay(15L) }
                assertFalse(created.singlePlayback.waitingForConnectivitySlot0)
                assertEquals("ch-net", engine.opens.last().channelId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    @Test
    fun offlineProxyFailure_waitsAndReopensWhenTheHostReportsThePathIsBack() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-proxy")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val gate = HostConnectivityGate()
            val syncPlatform = object : SourceSyncPlatform by JvmSourceSyncPlatform() {
                override fun hasInternetCapability(): Boolean = gate.isOnline
            }
            val engine = RecordingEngine()
            val src = source(id = "s1", type = SourceType.M3U_PLAYLIST)
            val ch = ChannelEntity(
                channelId = "ch-proxied",
                sourceId = src.id,
                streamRef = "https://example.com/live.ts",
                title = "News 1",
                rawGroup = "News",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            val created = createStore(db, scope, mainDisp, engine = engine, sourceSyncPlatform = syncPlatform).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }
                created.openChannelInSinglePlayer(ch)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }

                gate.update(false)
                created.singlePlayback.handleSlotPlayerError(
                    0,
                    SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, httpStatusCode = gate.providerHttpStatus(502)),
                )
                assertTrue(created.singlePlayback.waitingForConnectivitySlot0)
                assertTrue(created.uiState.value.unhealthyChannelIds.isEmpty())

                val opensBefore = engine.opens.size
                if (gate.update(true)) created.onConnectivityRestored()
                withTimeout(3_000L) { while (engine.opens.size <= opensBefore) delay(15L) }
                assertFalse(created.singlePlayback.waitingForConnectivitySlot0)
                assertEquals("ch-proxied", engine.opens.last().channelId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // P14: Watch Next sync throttled during active non-live playback & flushed on pause
    // -------------------------------------------------------------------------

    @Test
    fun p14_watchNextSync_throttledDuringActiveNonLivePlaybackAndFlushedOnPause() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-p14")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val publishCalls = AtomicInteger(0)
            val fakeElapsedMs = AtomicLong(10_000L)
            val platform = object : StorePlatformHost by JvmStorePlatformHost() {
                override fun elapsedRealtimeMs(): Long = fakeElapsedMs.get()
            }
            val tvHook = object : TvHomeHook {
                override val isSupported: Boolean = true
                override fun invalidateCache() = Unit
                override suspend fun syncHomeChannel(
                    favoriteChannels: List<ChannelEntity>,
                    liveGames: List<GameEventItem>,
                    allEnabledChannels: List<ChannelEntity>,
                    channelPrefs: Map<String, ChannelPrefEntity>,
                ) = Unit
                override suspend fun publishWatchNext(
                    progressItems: List<PlaybackProgressEntity>,
                    recordings: List<Recording>,
                    allEnabledChannels: List<ChannelEntity>,
                    liveReplayIds: Set<String>,
                    channelPrefs: Map<String, ChannelPrefEntity>,
                    channelsByIdOverride: Map<String, ChannelEntity>?,
                    channelsByFeedKey: Map<String, List<ChannelEntity>>?,
                    channelsByNormTitle: Map<String, List<ChannelEntity>>?,
                    canPublishDownload: (com.dialbird.app.data.db.VodDownloadEntity) -> Boolean,
                ) {
                    publishCalls.incrementAndGet()
                }
            }
            val engine = RecordingEngine()
            val created = createStore(db, scope, mainDisp, engine = engine, storePlatform = platform, tvHomeHook = tvHook).also { store = it }
            withContext(mainDisp) {
                created.catalogProjection.hasLoadedRecordings = true
                created.catalogProjection.hasLoadedReplays = true
                created.mutableUiState.update { it.copy(hasLoadedCatalog = true) }

                val item = PlaybackProgressEntity(
                    profileId = "default",
                    itemKey = "replay:r1",
                    itemType = "replay",
                    itemId = "r1",
                    title = "Replay 1",
                    positionMs = 60_000L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = 1_700_000_000_000L,
                )
                created.catalogProjection.rawContinueWatching = listOf(item)

                // Initial publish succeeds
                created.catalogProjection.scheduleTvHomeWatchNextSync(listOf(item))
                withTimeout(2_000L) { while (publishCalls.get() < 1) delay(20L) }
                assertEquals(1, publishCalls.get())

                // Simulate active non-live playback on slot 0
                engine.acquireSlot(0).open(
                    ResolvedPlaybackRequest(url = "https://example.com/replay.mp4", userAgent = ""),
                    SlotPlaybackConfig(channelId = "r1", isLive = false, playWhenReady = true),
                )
                created.mutableUiState.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = true,
                            isLiveStream = false,
                            isPaused = false,
                        ),
                    )
                }

                // 10 s later: throttled!
                fakeElapsedMs.addAndGet(10_000L)
                val priorJobs = created.jobs.activeTrackedSnapshot().toSet()
                created.catalogProjection.scheduleTvHomeWatchNextSync(listOf(item.copy(positionMs = 70_000L)))
                assertTrue(created.catalogProjection.pendingWatchNextDeferred)
                withTimeout(5_000L) { (created.jobs.activeTrackedSnapshot() - priorJobs).forEach { it.join() } }
                assertEquals("Watch Next should NOT publish every 10 s during active non-live playback", 1, publishCalls.get())

                // Flushing on pause publishes immediately
                created.catalogProjection.flushDeferredTvHomeWatchNextSync()
                withTimeout(2_000L) { while (publishCalls.get() < 2) delay(20L) }
                assertEquals(2, publishCalls.get())
                assertFalse(created.catalogProjection.pendingWatchNextDeferred)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M092: >30 progress rows preserved in progressByKey across recordings, downloads, catalog & parentRules
    // -------------------------------------------------------------------------

    @Test
    fun m092_progressByKeyPreservesAll35RowsAcrossRecordingsDownloadsCatalogAndParentRules() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m092")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val nowMs = System.currentTimeMillis()
            val src = source(id = "s1", type = SourceType.M3U_PLAYLIST)
            val ch = ChannelEntity(
                channelId = "ch-m092",
                sourceId = src.id,
                streamRef = "https://example.invalid/live.ts",
                title = "News 1",
                rawGroup = "News",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            val rows = (1..35).map { idx ->
                PlaybackProgressEntity(
                    profileId = "default",
                    itemKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod-$idx"),
                    itemType = "iptv_vod",
                    itemId = "vod-$idx",
                    title = "Movie $idx",
                    positionMs = 600_000L + idx * 1_000L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = nowMs - (idx * 60_000L),
                )
            }
            db.playbackProgressDao().upsertAll(rows)

            val created = createStore(db, scope, mainDisp).also { store = it }
            withContext(mainDisp) {
                created.catalogProjection.observeDatabase()
                created.catalogProjection.reloadProfileScopedState("default")
                val oldestKey = PlaybackProgressEntity.buildKey("iptv_vod", "vod-35")
                withTimeout(5_000L) {
                    while (created.uiState.value.progressByKey.size < 35) delay(15L)
                }
                assertEquals(30, created.uiState.value.continueWatching.size)
                assertTrue(oldestKey in created.uiState.value.progressByKey)

                // Trigger recording observer projection
                db.recordingDao().insert(
                    Recording(
                        id = "rec-m092",
                        channelId = ch.channelId,
                        sourceId = src.id,
                        channelTitle = ch.title,
                        groupKey = "News",
                        feedKey = ch.canonicalKey,
                        title = "Recorded Show",
                        startMs = nowMs - 3_600_000L,
                        endMs = nowMs - 1_800_000L,
                        status = Recording.COMPLETE,
                    ),
                )
                withTimeout(5_000L) { while (created.uiState.value.recordings.isEmpty()) delay(15L) }
                assertEquals(30, created.uiState.value.continueWatching.size)
                assertEquals(35, created.uiState.value.progressByKey.size)
                assertTrue(oldestKey in created.uiState.value.progressByKey)

                // Trigger download observer projection
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "dl-m092",
                        profileId = "default",
                        sourceId = src.id,
                        itemKind = "iptv_movie",
                        itemId = "vod-1",
                        title = "Movie 1",
                        streamRef = "https://example.invalid/m1.mp4",
                        localPath = "/tmp/m1.mp4",
                        status = VodDownloadEntity.STATUS_COMPLETED,
                    ),
                )
                withTimeout(5_000L) { while (created.uiState.value.vodDownloads.isEmpty()) delay(15L) }
                assertEquals(30, created.uiState.value.continueWatching.size)
                assertEquals(35, created.uiState.value.progressByKey.size)

                // Trigger catalog projection & applyParentRules
                created.catalogProjection.reloadCatalogFromDb(force = true)
                assertEquals(30, created.uiState.value.continueWatching.size)
                assertEquals(35, created.uiState.value.progressByKey.size)

                created.parentalSession.applyParentRules(ParentRules(enabled = true, unlocked = true))
                assertEquals(30, created.uiState.value.continueWatching.size)
                assertEquals(35, created.uiState.value.progressByKey.size)
                assertTrue(created.singlePlayback.resolveResumablePositionMs(oldestKey) > 0L)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // M097: Live tune checks unfiltered EPG rating even when filtered UI EPG hides over-rated row
    // -------------------------------------------------------------------------

    @Test
    fun m097_liveTuneBlocksOverRatedBroadcastExcludedFromFilteredUiEpg() = runBlocking {
        val db = newInMemoryDb()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep32b1-m097")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var store: DialbirdStore? = null
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            val engine = RecordingEngine()
            val src = source(id = "s1", type = SourceType.M3U_PLAYLIST)
            val ch = ChannelEntity(
                channelId = "ch-rated",
                sourceId = src.id,
                streamRef = "https://example.invalid/live/rated.ts",
                tvgId = "drama.epg",
                tvgIdLower = "drama.epg",
                title = "Drama HD",
                rawGroup = "Entertainment",
                visibility = "visible",
            )
            val overRatedProg = EpgProgramEntity(
                sourceId = src.id,
                tvgIdLower = "drama.epg",
                startEpochSec = nowSec - 600L,
                endEpochSec = nowSec + 1_800L,
                title = "Mature Late Drama",
                contentRating = "TV-MA",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(listOf(overRatedProg))

            val prefs = InMemoryPreferencesStore()
            val parental = ParentalControls(prefs).apply {
                setPin("1234")
                save(ParentRules(enabled = true, unlocked = false, maxRating = "PG"))
            }
            val created = createStore(db, scope, mainDisp, engine = engine, prefs = prefs).also { store = it }
            withContext(mainDisp) {
                created.hostLifecycle.isHostForeground = true
                created.parentalSession.applyParentRules(parental.rules())
                created.catalogProjection.reloadCatalogFromDb(force = true)
                withTimeout(5_000L) { while (created.uiState.value.visibleChannels.isEmpty()) delay(15L) }

                // Filtered UI EPG omits the TV-MA programme, yet live tune MUST still inspect unfiltered EPG and block!
                val filteredUiPrograms = created.epgGuide.queryChannelPrograms(listOf(ch), nowSec - 1_800L, nowSec + 3_600L)[ch.channelId].orEmpty()
                assertTrue("Filtered guide query must omit over-rated programme", filteredUiPrograms.isEmpty())
                assertTrue("UI EPG summary must omit over-rated programme", created.uiState.value.epgByChannelId[ch.channelId].isNullOrEmpty())

                created.openChannelInSinglePlayer(ch)
                assertTrue(awaitCondition(5_000L) { created.uiState.value.activeSection == NavSection.SETTINGS })
                assertTrue("Over-rated live broadcast must NOT open in player", engine.opens.isEmpty())
                assertFalse(created.uiState.value.singlePlayer.isSinglePlayerOpen)
                assertEquals(NavSection.SETTINGS, created.uiState.value.activeSection)

                // Unlocking parental rules allows live tune to proceed.
                created.parentalSession.applyParentRules(ParentRules(enabled = true, unlocked = true, maxRating = "PG"))
                created.openChannelInSinglePlayer(ch)
                withTimeout(3_000L) { while (engine.opens.isEmpty()) delay(10L) }
                assertEquals(1, engine.opens.size)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } })
            mainExec.shutdownNow()
        }
    }
}
