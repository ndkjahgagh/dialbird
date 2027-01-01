package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.StandingGroup
import com.dialbird.app.sports.TeamBoxScoreSection
import com.dialbird.app.sports.TeamStandingRow
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegmentType
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class Wave7BCoreVmUxFeaturesTest {

    private data class OpenedCall(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    )

    private class FakePlaybackEngine : PlaybackEngine {
        val openedCalls = CopyOnWriteArrayList<OpenedCall>()
        val captionOffsets = CopyOnWriteArrayList<Long>()
        val seekCalls = CopyOnWriteArrayList<Pair<Int, Long>>()
        val stoppedSlots = CopyOnWriteArrayList<Int>()
        val releasedSlots = CopyOnWriteArrayList<Int>()
        val focusedAudioSlots = CopyOnWriteArrayList<Int>()
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = java.util.concurrent.ConcurrentHashMap<Int, FakeSlotHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        private val nextPrepGen = java.util.concurrent.atomic.AtomicLong(1L)
        @Volatile var simulatedPositionMs: Long = 0L
        @Volatile var simulatedDurationMs: Long = 100_000L
        @Volatile var diagnosticsSequence: MutableList<StreamDiagnosticsSnapshot> = mutableListOf()
        private val diagIdx = java.util.concurrent.atomic.AtomicInteger(0)

        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.computeIfAbsent(slotId) { FakeSlotHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            releasedSlots.add(slotId)
            handles.remove(slotId)
            _slots.update { it - slotId }
        }

        override fun setFocusedAudioSlot(slotId: Int) {
            focusedAudioSlots.add(slotId)
        }

        override fun updateCaptionOffsetMs(offsetMs: Long) {
            captionOffsets.add(offsetMs)
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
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
                        )
                        )
                }
            }

            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) {
                seekCalls.add(slotId to positionMs)
                simulatedPositionMs = positionMs
            }

            override fun stop() {
                stoppedSlots.add(slotId)
            }

            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: com.dialbird.app.player.BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: com.dialbird.app.player.TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: com.dialbird.app.player.VideoDecoderMode?) = Unit
            override fun currentPositionMs(): Long? = simulatedPositionMs
            override fun durationMs(): Long? = simulatedDurationMs
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
                val seq = diagnosticsSequence
                if (seq.isEmpty()) return StreamDiagnosticsSnapshot.EMPTY
                val idx = diagIdx.getAndIncrement().coerceAtMost(seq.lastIndex)
                return seq[idx]
            }
        }
    }

    private fun runStoreTest(
        espnFetcherOverride: EspnFetcher? = null,
        introDbClientOverride: IntroDbClient? = null,
        speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)? = null,
        prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        dvrPlatformOverride: DvrPlatform? = null,
        userSyncTransport: WebDavSyncTransport = WebDavSyncTransport(),
        block: suspend (
            store: DialbirdStore,
            db: DialbirdDatabase,
            engine: FakePlaybackEngine,
            secrets: InMemorySecretStore,
            prefs: InMemoryPreferencesStore,
        ) -> Unit,
    ) = runBlocking {
        val (mainExec, mainThread) = newDaemonSingleThreadDispatcher("wave7b-main")
        var tempDir: File? = null
        var db: DialbirdDatabase? = null
        var scope: CoroutineScope? = null
        var store: DialbirdStore? = null
        var primaryFailure: Throwable? = null
        try {
            Dispatchers.setMain(mainThread)
            val createdDir = Files.createTempDirectory("dialbird-wave7b-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(File(createdDir, "test.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainThread).also { scope = it }
            val engine = FakePlaybackEngine()
            val secrets = InMemorySecretStore()
            val nowMs = 1_796_500_000_000L
            val persistedCaptionOffsets = java.util.concurrent.ConcurrentHashMap<String, Int>()
            val storePlatform = object : StorePlatformHost {
                override fun currentTimeMs(): Long = nowMs
                override fun elapsedRealtimeMs(): Long = 10_000L
                override fun getVodCaptionOffsetMs(scopeKey: String): Int? = persistedCaptionOffsets[scopeKey]
                override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) {
                    if (offsetMs == 0) persistedCaptionOffsets.remove(scopeKey)
                    else persistedCaptionOffsets[scopeKey] = offsetMs
                }
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                secretStore = secrets,
                dbProvider = { openedDb },
                playbackEngine = engine,
                storePlatform = storePlatform,
                dvrPlatform = dvrPlatformOverride ?: JvmDvrPlatform(prefs),
                espnFetcher = espnFetcherOverride,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainThread,
                autoStartStartupLoads = false,
                userSyncTransport = userSyncTransport,
                introDbClientOverride = introDbClientOverride,
                speedTestRunnerOverride = speedTestRunnerOverride,
            ).also { store = it }
            withContext(mainThread) {
                createdStore.onForegroundStart()
                block(createdStore, openedDb, engine, secrets, prefs)
            }
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            IptvHttpClient.configureDoh(false, "cloudflare")
            var teardownFailure: Throwable? = null
            try {
                val curDb = db
                val curScope = scope
                if (curDb != null && curScope != null) {
                    closeDatabaseAfterWork(
                        scope = curScope,
                        db = curDb,
                        store = store,
                        onBeforeJoin = { withContext(mainThread) { store?.onCleared() } },
                    )
                } else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        withContext(mainThread) { store?.onCleared() }
                        scope?.coroutineContext?.get(kotlinx.coroutines.Job)?.cancelAndJoin()
                        store?.awaitDetachedShutdownWork()
                    }
                    db?.close()
                }
            } catch (t: Throwable) {
                teardownFailure = t
            } finally {
                runCatching { tempDir?.deleteRecursively() }
                Dispatchers.resetMain()
                mainExec.shutdownNow()
            }
            if (teardownFailure != null) {
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(teardownFailure) else throw teardownFailure
            }
        }
    }

    @Test
    fun syncedUxSettingsWatchlistFollowRulesAndE2eSyncReload() = runStoreTest(
        userSyncTransport = WebDavSyncTransport(
            rawExecutor = { spec ->
                // Remote already holds updated UX settings + watchlist item from another device
                val remotePayload = """
                    {"app":"Dialbird","schemaVersion":2,"exportedAtEpochMs":1796500001000,"deviceId":"remote",
                     "uxSettings":{"showFormatBadges":false,"subUseMargins":true,"simpleTvMode":true,"rewindOnResumeSec":15,"watchedThresholdPercent":80,"dohEnabled":true,"dohProvider":"quad9","updatedAtEpochMs":1796500005000},
                     "vodWatchlist":[{"profileId":"default","itemKey":"movie:src1:999","itemKind":"MOVIE","itemId":"999","sourceId":"src1","title":"Remote Movie","addedAtEpochMs":1796500004000,"updatedAtEpochMs":1796500004000}]
                    }
                """.trimIndent()
                val encrypted = com.dialbird.app.data.config.ConfigBackupCodec.encryptBackupJson(
                    remotePayload,
                    "wave7b-passphrase",
                )
                when (spec.method) {
                    "GET" -> HttpRawResponse(200, spec.url, encrypted.encodeToByteArray(), encrypted, headers = mapOf("ETag" to listOf("\"fixture-version\"")))
                    "PUT" -> HttpRawResponse(201, spec.url, ByteArray(0), "")
                    else -> HttpRawResponse(405, spec.url, ByteArray(0), "")
                }
            },
        ),
    ) { store, db, _, secrets, prefs ->
        // Initial defaults
        assertTrue(store.uiState.value.showFormatBadges)
        assertFalse(store.uiState.value.subUseMargins)
        assertFalse(store.uiState.value.simpleTvMode)
        assertEquals(0, store.uiState.value.rewindOnResumeSec)
        assertEquals(90, store.uiState.value.watchedThresholdPercent)
        assertFalse(store.uiState.value.dohEnabled)
        assertEquals(DohProvider.CLOUDFLARE, store.uiState.value.dohProvider)

        // Mutate UX settings and verify persistence + DoH configuration
        store.setShowFormatBadges(false)
        store.setSubUseMargins(true)
        store.setSimpleTvMode(true)
        store.setRewindOnResumeSec(99) // clamped to 30
        store.setWatchedThresholdPercent(60) // clamped to 75
        store.setDohSettings(true, DohProvider.GOOGLE)

        val st = store.uiState.value
        assertFalse(st.showFormatBadges)
        assertTrue(st.subUseMargins)
        assertTrue(st.simpleTvMode)
        assertEquals(30, st.rewindOnResumeSec)
        assertEquals(75, st.watchedThresholdPercent)
        assertTrue(st.dohEnabled)
        assertEquals(DohProvider.GOOGLE, st.dohProvider)
        assertTrue(IptvHttpClient.isDohEnabled())
        assertEquals(DohProvider.GOOGLE, IptvHttpClient.currentDohProvider())
        assertEquals(30, UxPreferencesStore.readUxSettings(prefs).rewindOnResumeSec)

        // Local VOD Watchlist toggle & lookup
        val added = store.toggleVodWatchlist(
            VodWatchlistItem(
                itemKey = "movie:src1:550",
                itemKind = "MOVIE",
                itemId = "550",
                sourceId = "src1",
                title = "Fight Club",
            ),
        )
        assertTrue(added)
        assertTrue(store.isInVodWatchlist("550", "MOVIE", "src1"))
        assertFalse(store.toggleVodWatchlist("550", "MOVIE", "src1"))
        assertFalse(store.isInVodWatchlist("550", "MOVIE", "src1"))

        // E2E UserSync applies remote snapshot and reloads UX settings, DoH, and Watchlist
        store.saveUserSyncConfig(
            UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com/sync",
                webDavUsername = "u",
                webDavPassword = "p",
                syncPassphrase = "wave7b-passphrase",
            ),
        )
        val syncRes = store.syncNowWithUserRemoteAsync()
        assertTrue(syncRes is UserSyncResult.Success)
        val synced = store.uiState.value
        assertEquals(15, synced.rewindOnResumeSec)
        assertEquals(80, synced.watchedThresholdPercent)
        assertTrue(synced.dohEnabled)
        assertEquals(DohProvider.QUAD9, synced.dohProvider)
        assertEquals(DohProvider.QUAD9, IptvHttpClient.currentDohProvider())
        assertTrue(store.isInVodWatchlist("999", "MOVIE", "src1"))
    }

    @Test
    fun rewindOnResumeWatchedThresholdUnifiedContinueWatchingAndFollowProgramme() {
        val dvrDelegate = JvmDvrPlatform(InMemoryPreferencesStore())
        val scheduled = CopyOnWriteArrayList<Recording>()
        runStoreTest(
            dvrPlatformOverride = object : DvrPlatform by dvrDelegate {
                override suspend fun scheduleRecording(
                    item: Recording,
                    prePaddingMinutes: Int,
                    postPaddingMinutes: Int,
                ): Recording {
                    val created = item.copy(id = "rec-${scheduled.size + 1}", status = Recording.SCHEDULED)
                    scheduled.add(created)
                    return created
                }
            },
        ) { store, db, _, secrets, _ ->
            store.setRewindOnResumeSec(10)
            store.setWatchedThresholdPercent(80)

            val src = PlaylistSourceEntity(
                id = "src-1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-espn",
                sourceId = "src-1",
                streamRef = "https://cdn.example.com/live/espn.m3u8",
                tvgId = "espn",
                tvgIdLower = "espn",
                title = "ESPN HD",
                channelNumber = 206,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            secrets.setSecrets("src-1", SourceSecrets(playlistUrl = "https://cdn.example.com/list.m3u"))

        // Seed progress items: one at 60% (resumable with 10s rewind), one at 85% (>= 80% watched threshold!)
        val progResumable = PlaybackProgressEntity(
            profileId = "default",
            itemKey = PlaybackProgressEntity.buildKey("recording", "rec-a"),
            itemType = "recording",
            itemId = "rec-a",
            title = "Game Replay",
            channelId = "ch-espn",
            positionMs = 60_000L,
            durationMs = 100_000L,
            updatedAtEpochMs = 1_796_500_001_000L,
        )
        val progCompleted = PlaybackProgressEntity(
            profileId = "default",
            itemKey = PlaybackProgressEntity.buildKey("recording", "rec-b"),
            itemType = "recording",
            itemId = "rec-b",
            title = "Completed Game",
            channelId = "ch-espn",
            positionMs = 85_000L,
            durationMs = 100_000L,
            updatedAtEpochMs = 1_796_500_002_000L,
        )
        val plexItem = PlexMediaItem(
            ratingKey = "plex-10",
            key = "/library/metadata/10",
            type = "movie",
            title = "Plex Movie",
            durationMs = 120_000L,
            viewOffsetMs = 45_000L,
        )
        val jfItem = JellyfinItem(
            id = "jf-20",
            name = "Jellyfin Episode",
            type = "Episode",
            runTimeTicks = 120_000L * 10_000L,
            playbackPositionTicks = 30_000L * 10_000L,
        )

        val recA = Recording(
            id = "rec-a",
            channelId = "ch-espn",
            sourceId = "src-1",
            channelTitle = "ESPN HD",
            groupKey = "Sports",
            feedKey = "espn",
            title = "Game Replay",
            startMs = 1_796_490_000_000L,
            endMs = 1_796_493_600_000L,
            status = Recording.COMPLETE,
        )
        val progOrphan = PlaybackProgressEntity(
            profileId = "default",
            itemKey = PlaybackProgressEntity.buildKey("recording", "rec-deleted"),
            itemType = "recording",
            itemId = "rec-deleted",
            title = "Deleted Or Restricted Recording",
            channelId = "ch-espn",
            positionMs = 40_000L,
            durationMs = 100_000L,
            updatedAtEpochMs = 1_796_500_003_000L,
        )

        store.mutableUiState.update { cur ->
            cur.copy(
                enabledModules = EnabledAppModules(
                    iptvLive = true,
                    dvrRecordings = true,
                    iptvVod = true,
                    plex = true,
                    jellyfin = true,
                ),
                modulesConfigured = true,
                iptvVodEnabled = true,
                sources = listOf(src),
                allEnabledChannels = listOf(ch),
                visibleChannels = listOf(ch),
                recordings = listOf(recA),
                continueWatching = listOf(progResumable, progCompleted, progOrphan),
                progressByKey = mapOf(
                    progResumable.itemKey to progResumable,
                    progCompleted.itemKey to progCompleted,
                    progOrphan.itemKey to progOrphan,
                ),
                plex = cur.plex.copy(
                    isConfigured = true,
                    hubs = listOf(PlexHub(title = "Continue Watching", hubIdentifier = "home.continue", items = listOf(plexItem))),
                ),
                jellyfin = cur.jellyfin.copy(
                    isConfigured = true,
                    resumeItems = listOf(jfItem),
                ),
            )
        }

        // Rewind on resume applied cleanly
        val savedRecA = store.getSavedWatchProgress("recording", "rec-a")
        assertNotNull(savedRecA)
        assertEquals(50_000L, savedRecA!!.positionMs) // 60_000 - 10_000
        assertEquals(5_000L, store.applyRewindOnResume(5_000L)) // <= 10s not rewound below 0
        // >= 80% threshold treated as watched
        assertNull(store.getSavedWatchProgress("recording", "rec-b"))

        // Smart Continue Watching merges & excludes >= 80% item and fail-closed orphaned recordings, sorted by recency
        val unified = store.refreshUnifiedContinueWatching()
        assertTrue(unified.any { it.source == ContinueWatchingSource.PLEX && it.plexItem?.ratingKey == "plex-10" })
        assertTrue(unified.any { it.source == ContinueWatchingSource.JELLYFIN && it.jellyfinItem?.id == "jf-20" })
        assertTrue(unified.any { it.source == ContinueWatchingSource.DVR_RECORDING && it.key == progResumable.itemKey })
        assertFalse(unified.any { it.key == progCompleted.itemKey })
        assertFalse(unified.any { it.key == progOrphan.itemKey })
        assertEquals(ContinueWatchingSource.DVR_RECORDING, unified.first().source)

        // Follow-a-Programme + auto-DVR hook
        val nowSec = 1_796_500_000L
        val followedProg = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "espn",
            startEpochSec = nowSec + 600L,
            endEpochSec = nowSec + 4200L,
            title = "SportsCenter Live",
        )
        // Seed Room too so a concurrent startup EPG rebuild cannot wipe epgByChannelId out from under the test.
        db.epgProgramDao().insertBatch(listOf(followedProg))
        val epgMap = mapOf("ch-espn" to listOf(followedProg))
        store.mutableUiState.update { it.copy(epgByChannelId = epgMap) }
        val rule = store.toggleFollowProgramme(
            title = "SportsCenter",
            channelId = "ch-espn",
            notifyBeforeMinutes = 30,
            notifyEnabled = true,
            autoRecord = true,
        )
        assertNotNull(rule)
        kotlinx.coroutines.withTimeout(10_000L) {
            while (store.uiState.value.upcomingFollowedMatches.isEmpty()) {
                kotlinx.coroutines.delay(15L)
            }
        }
        val matches = store.uiState.value.upcomingFollowedMatches
        assertEquals(1, matches.size)
        assertEquals("SportsCenter Live", matches.first().programTitle)
        assertEquals(listOf("SportsCenter Live"), scheduled.map { it.title })

        store.removeFollowedProgramme(rule!!.id)
        assertTrue(store.uiState.value.followedProgrammes.isEmpty())
        }
    }

    @Test
    fun keypad5To6DigitJumpSyntheticCatchupDispatcharrVariantsAndPerVodCaptionOffset() = runStoreTest { store, _, engine, secrets, _ ->
        val src = PlaylistSourceEntity(
            id = "src-xc",
            name = "Dispatcharr Source",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val cuSrc = PlaylistSourceEntity(
            id = "src-cu",
            name = "Archive Source",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val ch6 = ChannelEntity(
            channelId = "ch-6digit",
            sourceId = "src-xc",
            streamRef = "https://dsp.example.com/proxy/ts/stream/abc-1",
            title = "Six Digit Channel",
            channelNumber = 123456,
            canonicalKey = "nba_tv",
        )
        val chVariant = ChannelEntity(
            channelId = "ch-6digit-alt",
            sourceId = "src-xc",
            streamRef = "https://dsp.example.com/proxy/ts/stream/abc-2",
            title = "Six Digit Channel Backup",
            channelNumber = 123457,
            canonicalKey = "nba_tv",
        )
        val chNoCatchupFlag = ChannelEntity(
            channelId = "ch-archive-peer",
            sourceId = "src-cu",
            streamRef = "xtream:live:4455.ts",
            title = "Archive Peer",
            channelNumber = 105,
            hasCatchup = false,
        )
        val chCatchupFlag = ChannelEntity(
            channelId = "ch-archive-flag",
            sourceId = "src-cu",
            streamRef = "xtream:live:4456.ts",
            title = "Archive Flagged",
            channelNumber = 106,
            hasCatchup = true,
        )
        secrets.setSecrets("src-xc", SourceSecrets(dispatcharrUrl = "https://dsp.example.com"))
        secrets.setSecrets(
            "src-cu",
            SourceSecrets(
                xtreamBaseUrl = "https://xt.example.com",
                xtreamUsername = "u",
                xtreamPassword = "p",
            ),
        )
        store.mutableUiState.update { cur ->
            cur.copy(
                sources = listOf(src, cuSrc),
                allEnabledChannels = listOf(ch6, chVariant, chNoCatchupFlag, chCatchupFlag),
                visibleChannels = listOf(ch6, chVariant, chNoCatchupFlag, chCatchupFlag),
            )
        }

        // 6-digit keypad jump & prefix fallback
        val duplicate = ch6.copy(channelId = "other-six")
        store.mutableUiState.update { it.copy(visibleChannels = listOf(ch6, duplicate)) }
        assertEquals(2, store.channelNumberMatches("123456").size)
        assertEquals(2, store.channelNumberMatches("12345").size)
        assertTrue(store.channelNumberMatches("1234567").isEmpty())
        store.mutableUiState.update { it.copy(visibleChannels = emptyList()) }
        assertTrue(store.channelNumberMatches("123456").isEmpty())
        store.mutableUiState.update { it.copy(visibleChannels = it.allEnabledChannels) }
        val jumped6 = store.jumpToChannelNumber("123456")
        assertEquals("ch-6digit", jumped6?.channelId)
        assertEquals("ch-6digit", store.uiState.value.singlePlayer.activeChannelId)

        // Dispatcharr alternative stream variants exposed & switchable
        assertTrue(store.uiState.value.singlePlayer.streamVariants.size >= 2)
        assertTrue(store.switchActiveChannelStreamVariant("ch:ch-6digit-alt"))
        assertEquals("ch-6digit-alt", store.uiState.value.singlePlayer.activeChannelId)

        // Prefix / normalized fallback: "00105" -> channel 105
        val jumpedZeroPadded = store.jumpToChannelNumber("00105")
        assertEquals("ch-archive-peer", jumpedZeroPadded?.channelId)

        // Synthetic catch-up playback on past programme lacking explicit catchup flag on catch-up-capable source
        val nowSec = 1_796_500_000L
        val pastProg = EpgProgramEntity(
            sourceId = "src-cu",
            tvgIdLower = "peer",
            startEpochSec = nowSec - 7200L,
            endEpochSec = nowSec - 3600L,
            title = "Earlier Match",
        )
        val req = store.resolveCatchupWithSyntheticFallbackAtDnsIndex(
            channel = chNoCatchupFlag,
            program = pastProg,
            source = cuSrc,
            secrets = secrets.getSecrets("src-cu"),
            nowEpochSec = nowSec,
        )
        assertNotNull(req)
        assertTrue(req!!.url.contains("/timeshift/u/p/60/"))
        store.playSyntheticCatchup(chNoCatchupFlag, pastProg)
        assertTrue(store.uiState.value.singlePlayer.isCatchupPlayback)

        // Per-VOD captionOffsetMs persistence (does not bleed across titles)
        store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = true))
        val movieA = VodCatalogItem(
            id = "movA",
            sourceId = "src-cu",
            kind = VodKind.MOVIE,
            title = "Movie A",
            categoryId = "cat-movies",
            categoryName = "Movies",
            streamRef = "https://xt.example.com/movie/u/p/1.mp4",
        )
        val movieB = VodCatalogItem(
            id = "movB",
            sourceId = "src-cu",
            kind = VodKind.MOVIE,
            title = "Movie B",
            categoryId = "cat-movies",
            categoryName = "Movies",
            streamRef = "https://xt.example.com/movie/u/p/2.mp4",
        )
        store.openIptvVodPlayback(movieA)
        store.setVodCaptionOffsetMs(1500L)
        assertEquals(1500L, store.uiState.value.captionStyle.offsetMs)
        assertEquals(1500L, engine.captionOffsets.last())

        // Opening Movie B resets offset to 0 (no global bleed!)
        store.openIptvVodPlayback(movieB)
        assertEquals(0L, store.uiState.value.captionStyle.offsetMs)
        assertEquals(0L, engine.captionOffsets.last())

        // Re-opening Movie A restores 1500L
        store.openIptvVodPlayback(movieA)
        assertEquals(1500L, store.uiState.value.captionStyle.offsetMs)
    }

    @Test
    fun liveHandoffColdAndWarmOpenTheSameProviderStartAndAFailedLookupKeepsItsBookmark() {
        val prefs = InMemoryPreferencesStore()
        val source = PlaylistSourceEntity(
            id = "archive", name = "Archive", sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
        )
        val channel = ChannelEntity(
            channelId = "channel", sourceId = source.id, title = "TV", streamRef = "xtream:live:4456.ts",
            tvgIdLower = "tv", hasCatchup = true, catchupType = "xc", catchupDays = 7,
        )
        val now = 1_796_500_000L
        val providerStart = now - 2400L
        val show = EpgProgramEntity(
            sourceId = source.id, tvgIdLower = "tv", title = "Show",
            startEpochSec = providerStart, endEpochSec = providerStart + 3600L,
        ).withDisplayOffset(30)
        fun seed(store: DialbirdStore, ch: ChannelEntity, warm: Boolean) {
            store.catalogProjection.catalogIndex = com.dialbird.app.store.CatalogIndex(listOf(ch))
            store.mutableUiState.update {
                it.copy(
                    sources = listOf(source), allEnabledChannels = listOf(ch), visibleChannels = listOf(ch),
                    epgByChannelId = if (warm) mapOf(ch.channelId to listOf(show)) else emptyMap(),
                )
            }
        }
        fun save() = runStoreTest(prefs = prefs) { store, _, _, _, _ ->
            seed(store, channel, true)
            store.singlePlayback.liveWatchStartedEpochSec = now - 150L
            store.singlePlayback.liveWatchChannelId = channel.channelId
            val state = store.uiState.value
            val live = state.singlePlayer.copy(
                currentProgramStartSec = show.startEpochSec, currentProgramEndSec = show.endEpochSec,
                currentProgramTitle = show.title, currentProgramProviderStartSec = providerStart,
            )
            store.singlePlayback.recordLiveHandoffIfEligible(state.copy(singlePlayer = live), channel)
            assertEquals(providerStart, store.singlePlayback.loadFreshLiveHandoff()?.providerStartEpochSec)
        }
        save()
        runStoreTest(prefs = prefs) { store, _, engine, _, _ ->
            seed(store, channel.copy(streamRef = ""), false)
            assertTrue(store.singlePlayback.resumeLiveHandoff())
            kotlinx.coroutines.withTimeout(5000L) {
                while (store.uiState.value.singlePlayer.isBuffering) kotlinx.coroutines.delay(10L)
            }
            assertTrue(engine.openedCalls.isEmpty())
            assertNotNull(store.singlePlayback.loadFreshLiveHandoff())
        }
        val urls = mutableListOf<String>()
        for (warm in listOf(false, true)) {
            if (warm) save()
            runStoreTest(prefs = prefs) { store, _, engine, secrets, _ ->
                seed(store, channel, warm)
                secrets.setSecrets(source.id, SourceSecrets(
                    xtreamBaseUrl = "https://xt.example.com", xtreamUsername = "u", xtreamPassword = "p",
                ))
                assertTrue(store.singlePlayback.resumeLiveHandoff())
                kotlinx.coroutines.withTimeout(5000L) {
                    while (engine.openedCalls.isEmpty()) kotlinx.coroutines.delay(10L)
                }
                val opened = engine.openedCalls.single()
                assertTrue(opened.request.url.contains("/timeshift/u/p/"))
                urls += opened.request.url
                assertEquals(providerStart, store.uiState.value.singlePlayer.currentProgramProviderStartSec)
                assertNull(store.singlePlayback.loadFreshLiveHandoff())
            }
        }
        assertEquals(urls.first(), urls.last())

        save()
        runStoreTest(prefs = prefs) { store, _, _, _, _ ->
            seed(store, channel, false)
            store.mutableUiState.update { state ->
                state.copy(cast = state.cast.copy(connectionState = com.dialbird.app.cast.CastConnectionState.CONNECTING))
            }
            try {
                assertTrue(store.singlePlayback.resumeLiveHandoff())
                val request = store.castBridge.pendingCastTarget as ActivePlaybackTarget.CatchupProgram
                assertNotNull(store.singlePlayback.loadFreshLiveHandoff())
                store.singlePlayback.confirmCastHandoff(request.copy())
                assertNotNull(store.singlePlayback.loadFreshLiveHandoff())
                store.singlePlayback.confirmCastHandoff(request)
                assertNull(store.singlePlayback.loadFreshLiveHandoff())
            } finally {
                store.castBridge.pendingCastTarget = null
                store.castBridge.pendingCastStartPosMs = 0L
            }
        }
    }

    @Test
    fun externalSearchBypassesDisconnectedPlexAndReentersJellyfinSearch() = runStoreTest { store, _, _, _, _ ->
        store.mutableUiState.update {
            it.copy(
                modulesConfigured = true,
                enabledModules = it.enabledModules.copy(plex = true, jellyfin = true),
                selectedOnDemandSourceKey = "plex",
                plex = it.plex.copy(isConfigured = false),
                jellyfin = it.jellyfin.copy(isConfigured = true),
            )
        }
        val initial = store.uiState.value.onDemandSearchRevision
        for (query in listOf("First", "Second")) {
            assertTrue(store.openOnDemandSearch(query))
            val state = store.uiState.value
            assertEquals(NavSection.VOD_LIBRARY, state.activeSection)
            assertEquals("jellyfin", state.selectedOnDemandSourceKey)
            assertEquals(query, state.jellyfin.searchQuery)
        }
        assertEquals(initial + 2, store.uiState.value.onDemandSearchRevision)
    }

    @Test
    fun liveMatchAppendWaitsForRecordingCapacityBeforeAccepting() = runStoreTest { store, _, _, secrets, _ ->
        val src = PlaylistSourceEntity(
            id = "mv-rec", name = "Recorder", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true, maxConnections = 1,
        )
        val other = src.copy(id = "mv-other")
        secrets.setSecrets(src.id, SourceSecrets(playlistUrl = "https://cdn.example.com/mv.m3u"))
        val ch = ChannelEntity(channelId = "mv-game", sourceId = src.id, streamRef = "https://cdn.example.com/3.m3u8", title = "Live")
        val game = GameEventItem(
            gameId = "nba_901", league = "nba", title = "BOS vs LAL", isLive = true,
            feeds = listOf(GameFeedOption(channelId = ch.channelId, sourceId = src.id, title = ch.title)),
        )
        store.mutableUiState.update {
            it.copy(
                activeSection = NavSection.MULTI_VIEW, sources = listOf(src, other),
                allEnabledChannels = listOf(ch), visibleChannels = listOf(ch), games = listOf(game),
                multiViewBudget = MultiViewBudget(
                    sourceConnectionSum = 2, deviceDecoderCap = 2, maxConcurrentTiles = 2,
                    isMultiViewSupported = true, allowedLayouts = listOf("2-split"),
                ),
            )
        }
        val recorder = Any()
        assertTrue(StreamCapacity.device.record(recorder, ProviderQuota(src.id, 1)))
        var accepted = 0
        try {
            store.pickLiveMatchToTile(0, game, 0) { accepted++ }
            assertEquals(0, accepted)
            assertTrue(store.uiState.value.multiView.tileChannels.isEmpty())
        } finally {
            StreamCapacity.device.release(recorder)
        }
        store.pickLiveMatchToTile(0, game, 0) { accepted++ }
        assertEquals(1, accepted)
        assertEquals(ch.channelId, store.uiState.value.multiView.tileChannels.single().channelId)
    }

    @Test
    fun multiViewPresetsZeroRebufferFocusAndLiveMatchPicker() = runStoreTest { store, _, engine, secrets, _ ->
        val src = PlaylistSourceEntity(
            id = "src-mv",
            name = "MV",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
            maxConnections = 4,
        )
        secrets.setSecrets("src-mv", SourceSecrets(playlistUrl = "https://cdn.example.com/mv.m3u"))
        val ch1 = ChannelEntity(channelId = "mv-1", sourceId = "src-mv", streamRef = "https://cdn.example.com/1.m3u8", title = "Game 1")
        val ch2 = ChannelEntity(channelId = "mv-2", sourceId = "src-mv", streamRef = "https://cdn.example.com/2.m3u8", title = "Game 2")
        val ch3 = ChannelEntity(channelId = "mv-3", sourceId = "src-mv", streamRef = "https://cdn.example.com/3.m3u8", title = "ESPN Live")
        val liveGame = GameEventItem(
            gameId = "nba_901",
            league = "nba",
            title = "BOS vs LAL",
            isLive = true,
            feeds = listOf(GameFeedOption(channelId = "mv-3", sourceId = "src-mv", title = "ESPN Live")),
            primaryChannelId = "mv-3",
        )
        store.mutableUiState.update { cur ->
            cur.copy(
                activeSection = NavSection.MULTI_VIEW,
                sources = listOf(src),
                allEnabledChannels = listOf(ch1, ch2, ch3),
                visibleChannels = listOf(ch1, ch2, ch3),
                games = listOf(liveGame),
                multiViewBudget = MultiViewBudget(
                    sourceConnectionSum = 4,
                    deviceDecoderCap = 4,
                    maxConcurrentTiles = 4,
                    isMultiViewSupported = true,
                    allowedLayouts = listOf("2-split", "2x2", "1+3"),
                ),
            )
        }
        store.setMultiViewLayoutPreset(MultiViewLayoutPreset.TWO_SIDE_BY_SIDE)
        assertEquals("TWO_SIDE_BY_SIDE", store.uiState.value.multiView.layout)
        assertEquals(MultiViewLayoutPreset.TWO_SIDE_BY_SIDE, store.uiState.value.multiView.layoutPreset)

        store.assignMultiViewChannels(listOf(ch1, ch2))
        assertEquals(2, store.uiState.value.multiView.tileChannels.size)

        val stoppedBeforeSwap = engine.stoppedSlots.size
        val releasedBeforeSwap = engine.releasedSlots.size
        store.focusAndZoomTileZeroRebuffer(1, toggleZoom = true)
        assertEquals(1, store.uiState.value.multiView.focusedTileIndex)
        assertEquals(1, store.uiState.value.multiView.audioPlayingTileIndex)
        assertEquals(1, store.uiState.value.multiView.primaryTileIndex)
        assertEquals(1, store.uiState.value.multiView.zoomedTileIndex)
        // Zero decoder teardown on focus/zoom swap
        assertEquals(stoppedBeforeSwap, engine.stoppedSlots.size)
        assertEquals(releasedBeforeSwap, engine.releasedSlots.size)

        // PIP preset & in-tile live match picker
        store.setMultiViewLayoutPreset(MultiViewLayoutPreset.PIP)
        assertEquals("PIP", store.uiState.value.multiView.layout)
        val mirror = ch1.copy(channelId = "mirror")
        val mirrorFeed = liveGame.feeds.single().copy(channelId = mirror.channelId)
        store.mutableUiState.update { it.copy(
            allEnabledChannels = it.allEnabledChannels + mirror,
            games = listOf(liveGame.copy(feeds = listOf(mirrorFeed) + liveGame.feeds)),
        ) }
        val matchOptions = store.liveMatchOptionsForTilePicker()
        assertEquals(listOf("mv-3"), matchOptions.single().feeds.map { it.channelId })
        assertEquals(1, matchOptions.size)
        // A restriction must block an otherwise playable feed even if its picker is already open.
        val originalParent = store.uiState.value.parent
        store.mutableUiState.update { it.copy(parent = originalParent.copy(enabled = true, unlocked = false)) }
        assertTrue(store.liveMatchOptionsForTilePicker().isEmpty())
        assertFalse(store.assignLiveMatchToTile(1, matchOptions.first()))
        assertEquals(ch2.channelId, store.uiState.value.multiView.tileChannels[1].channelId)
        store.mutableUiState.update { it.copy(parent = originalParent) }
        assertTrue(store.assignLiveMatchToTile(1, matchOptions.first()))
        assertEquals("mv-3", store.uiState.value.multiView.tileChannels[1].channelId)
        store.focusMultiViewTile(0)
        var accepted = false
        store.pickLiveMatchToTile(0, matchOptions.first(), 0) { accepted = true }
        assertFalse(accepted)
        assertFalse(store.assignLiveMatchToTile(0, matchOptions.first()))
        assertEquals(0, store.uiState.value.multiView.focusedTileIndex)
        store.mutableUiState.update { it.copy(unhealthyChannelIds = setOf(ch3.channelId)) }
        assertFalse(store.assignLiveMatchToTile(0, matchOptions.first()))
        store.mutableUiState.update {
            it.copy(unhealthyChannelIds = emptySet(), parent = it.parent.copy(enabled = true, unlocked = false))
        }
        assertTrue(store.liveMatchOptionsForTilePicker().isEmpty())
        assertFalse(store.assignLiveMatchToTile(0, matchOptions.first()))
        assertEquals(ch1.channelId, store.uiState.value.multiView.tileChannels[0].channelId)
    }

    @Test
    fun episodeSwitcherOptInIntroDbJellyfinTrickplaySkipSpeedTestDiagnosticsAndSports() = runStoreTest(
        espnFetcherOverride = object : EspnFetcher {
            override suspend fun fetchMyTeamsAndLeague(
                myTeams: List<com.dialbird.app.sports.MyTeamConfig>,
                targetScoreboard: ScoreboardConfig?,
                allScoreboards: List<ScoreboardConfig>,
                forceRefresh: Boolean,
                enabledLeagues: Set<String>,
            ): EspnFetchSnapshot = EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )

            override suspend fun fetchLeagueStandings(
                leagueKey: String,
                leagueLabel: String,
                sportPath: String,
                forceRefresh: Boolean,
            ): LeagueStandings = LeagueStandings(
                leagueKey = leagueKey,
                leagueLabel = leagueLabel,
                seasonLabel = "2026-27",
                groups = listOf(StandingGroup("East", listOf(TeamStandingRow(teamName = "Celtics", wins = "20", losses = "5")))),
            )

            override suspend fun fetchGameBoxScore(
                gameId: String,
                espnEventId: String,
                leagueKey: String,
                sportPath: String,
                isLive: Boolean,
                isCompleted: Boolean,
                forceRefresh: Boolean,
            ): GameBoxScore = GameBoxScore(
                gameId = gameId,
                espnEventId = espnEventId,
                leagueKey = leagueKey,
                statusDetail = "Final",
                homeTeam = TeamBoxScoreSection(teamName = "Celtics", score = "112"),
            )
        },
        introDbClientOverride = IntroDbClient(
            enabledProvider = { true },
            isOnlineProvider = { true },
            rawExecutor = { spec ->
                HttpRawResponse(
                    200,
                    spec.url,
                    ByteArray(0),
                    """{"intro":{"start_sec":5.0,"end_sec":45.0}}""",
                )
            },
        ),
        speedTestRunnerOverride = { _, label ->
            SpeedTestHistoryEntry(
                id = "spd-test-1",
                testedAtEpochMs = 1_796_500_000_000L,
                targetLabel = label ?: "Test Endpoint",
                downloadMbps = 185.5,
                latencyMs = 22L,
            )
        },
    ) { store, _, engine, secrets, _ ->
        // 1. Episode switcher + opt-in IntroDB gating
        val vodSrc = PlaylistSourceEntity(
            id = "src-vod",
            name = "VOD",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        secrets.setSecrets("src-vod", SourceSecrets(xtreamBaseUrl = "https://xt.example.com", xtreamUsername = "u", xtreamPassword = "p"))
        store.mutableUiState.update { it.copy(sources = listOf(vodSrc)) }
        store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = true))

        val seriesItem = VodCatalogItem(
            id = "ser-1",
            sourceId = "src-vod",
            kind = VodKind.SERIES,
            title = "Andor",
            categoryId = "cat-series",
            categoryName = "Series",
            year = "2022",
        )
        val ep1 = VodEpisodeItem(id = "ep-1", title = "Kassa", seasonNumber = 1, episodeNumber = 1, streamRef = "https://xt.example.com/series/u/p/1.mp4")
        val ep2 = VodEpisodeItem(id = "ep-2", title = "That Would Be Me", seasonNumber = 1, episodeNumber = 2, streamRef = "https://xt.example.com/series/u/p/2.mp4")
        store.openIptvVodPlayback(seriesItem, episode = ep1, nextEpisode = ep2, episodeQueue = listOf(ep1, ep2))
        assertEquals(2, store.getAdjacentSeriesEpisodes().size)
        assertEquals("ep-1", store.uiState.value.singlePlayer.activeEpisodeId)
        assertTrue(store.switchActiveSeriesEpisode(ep2))
        assertEquals("ep-2", store.uiState.value.singlePlayer.activeEpisodeId)

        // IntroDB disabled by default -> returns empty
        assertFalse(store.uiState.value.introDbEnabled)
        assertTrue(store.lookupIntroDbSegmentsForIptvVod(seriesItem, ep2, imdbId = "tt9253284").isEmpty())

        // Opt-in enabled -> returns segments and populates activeIntroDbSegments
        store.setIntroDbEnabled(true)
        val segs = store.lookupIntroDbSegmentsForIptvVod(seriesItem, ep2, imdbId = "tt9253284")
        assertEquals(1, segs.size)
        assertEquals(IntroDbSegmentType.INTRO, segs[0].type)
        assertEquals(5_000L, segs[0].startMs)
        assertEquals(1, store.uiState.value.singlePlayer.activeIntroDbSegments.size)

        val withIntro = store.uiState.value.singlePlayer
        assertTrue(withIntro.supportsSkipSegments)
        assertEquals(45_000L, withIntro.activeSkipSegment(5_100L)?.endMs)
        store.setIntroDbEnabled(false)
        val withoutIntro = store.uiState.value.singlePlayer
        assertFalse(withoutIntro.supportsSkipSegments)
        assertNull(withoutIntro.activeSkipSegment(5_100L))

        // 2. Jellyfin Trickplay & Event-Driven Auto-Skip
        val tp = JellyfinTrickplayInfo(
            itemId = "jf-item-1",
            mediaSourceId = "ms-1",
            width = 320,
            height = 180,
            tileWidth = 5,
            tileHeight = 5,
            thumbnailCount = 100,
            intervalMs = 10_000L,
        )
        store.mutableUiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(serverUrl = "https://jf.example.com"),
                singlePlayer = cur.singlePlayer.copy(
                    jellyfinTrickplay = tp,
                    activeMediaSegments = listOf(JellyfinMediaSegment("seg-intro", MediaSegmentType.INTRO, 5_000L, 45_000L)),
                ),
            )
        }
        val tileSpec = store.jellyfin.buildActiveTrickplayTileSpec(
            positionMs = 260_000L, // index 26 -> tileIndex 1, indexInTile 1 -> row 0, col 1
        )
        assertNotNull(tileSpec)
        assertEquals("https://jf.example.com/Videos/jf-item-1/Trickplay/320/1.jpg?mediaSourceId=ms-1", tileSpec!!.imageUrl)
        assertEquals(0, tileSpec.row)
        assertEquals(1, tileSpec.column)

        // Discrete playback callback auto-skip with dedup
        store.setJellyfinSkipSegmentMode(JellyfinSkipSegmentMode.AUTO_SKIP)
        var seekedTo = -1L
        val skipped = store.jellyfin.evaluateAutoSkipAtPosition(5_100L) { seekedTo = it }
        assertNotNull(skipped)
        assertEquals(45_000L, seekedTo)
        // Dedup prevents re-skipping same segment id
        assertNull(store.jellyfin.evaluateAutoSkipAtPosition(5_100L) { seekedTo = 999L })
        assertEquals(45_000L, seekedTo)

        // 3. Speed test & 30s channel diagnostics runner
        store.runNetworkSpeedTest("https://speed.example.com", "Primary CDN").join()
        val speedEntry = store.uiState.value.speedTest.lastResult
        assertNotNull(speedEntry)
        assertEquals(185.5, speedEntry!!.downloadMbps, 0.01)
        assertEquals(1, store.uiState.value.speedTest.history.size)

        val diagCh = ChannelEntity(
            channelId = "ch-diag",
            sourceId = "src-vod",
            streamRef = "https://xt.example.com/live/u/p/ch-diag.ts",
            title = "Diag Channel HD",
            rawGroup = "News",
            bucket = "News",
            visibility = "visible",
        )
        store.mutableUiState.update { it.copy(allEnabledChannels = it.allEnabledChannels + diagCh) }
        engine.diagnosticsSequence = mutableListOf(
            StreamDiagnosticsSnapshot.EMPTY.copy(videoBitrateKbps = 6000, bufferedDurationMs = 3000L, frameRate = 60f, rebufferCount = 0),
            StreamDiagnosticsSnapshot.EMPTY.copy(videoBitrateKbps = 7000, bufferedDurationMs = 3500L, frameRate = 60f, rebufferCount = 1),
            StreamDiagnosticsSnapshot.EMPTY.copy(videoBitrateKbps = 8000, bufferedDurationMs = 4000L, frameRate = 60f, rebufferCount = 1),
        )
        store.runChannelDiagnostics30s("ch-diag", durationSec = 3, sampleIntervalMs = 2L).join()
        val diagReport = store.channelDiagnostics30sFlow.value.report
        assertNotNull(diagReport)
        assertTrue(diagReport!!.completed)
        assertEquals(3, diagReport.durationSec)
        assertEquals(7000, diagReport.avgBitrateKbps)
        assertEquals(1, diagReport.totalRebuffers)

        // 4. Sports Standings & Box Scores + module gating
        store.loadLeagueStandings("basketball", "nba")?.join()
        val standings = store.uiState.value.sports.activeStandings
        assertNotNull(standings)
        assertEquals("2026-27", standings?.seasonLabel)

        store.loadGameBoxScore("basketball", "nba", "401")?.join()
        val box = store.uiState.value.sports.activeBoxScore
        assertNotNull(box)
        assertEquals("112", box?.homeTeam?.score)

        // Disable Sports module -> gating clears state and blocks fetches
        store.setEnabledAppModules(EnabledAppModules(iptvLive = true, sportsHub = false))
        assertNull(store.loadLeagueStandings("basketball", "nba"))
        assertNull(store.loadGameBoxScore("basketball", "nba", "401"))
        assertNull(store.uiState.value.sports.activeStandings)
        assertNull(store.uiState.value.sports.activeBoxScore)
    }

    @Test
    fun perVodCaptionOffsetPersistsAcrossStoreRestartWithoutGlobalBleed() {
        val sharedPrefs = InMemoryPreferencesStore()
        val src = PlaylistSourceEntity(
            id = "src-cap",
            name = "VOD Cap",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        val movieA = VodCatalogItem(
            id = "movCapA",
            sourceId = "src-cap",
            kind = VodKind.MOVIE,
            title = "Caption Movie A",
            categoryId = "cat-movies",
            categoryName = "Movies",
            streamRef = "https://xt.example.com/movie/u/p/10.mp4",
        )
        val movieB = VodCatalogItem(
            id = "movCapB",
            sourceId = "src-cap",
            kind = VodKind.MOVIE,
            title = "Caption Movie B",
            categoryId = "cat-movies",
            categoryName = "Movies",
            streamRef = "https://xt.example.com/movie/u/p/11.mp4",
        )

        runStoreTest(prefs = sharedPrefs) { store, _, engine, secrets, _ ->
            secrets.setSecrets("src-cap", SourceSecrets(xtreamBaseUrl = "https://xt.example.com", xtreamUsername = "u", xtreamPassword = "p"))
            store.mutableUiState.update { it.copy(sources = listOf(src)) }
            store.setEnabledAppModules(store.uiState.value.enabledModules.copy(iptvVod = true))
            store.openIptvVodPlayback(movieA)
            store.setVodCaptionOffsetMs(1750L)
            assertEquals(1750L, store.uiState.value.captionStyle.offsetMs)
            assertEquals(1750L, engine.captionOffsets.last())
        }

        // Fresh DialbirdStore sharing prefs restores 1750ms only for Movie A, keeping Movie B at 0ms
        runStoreTest(prefs = sharedPrefs) { store2, _, _, secrets2, _ ->
            secrets2.setSecrets("src-cap", SourceSecrets(xtreamBaseUrl = "https://xt.example.com", xtreamUsername = "u", xtreamPassword = "p"))
            store2.mutableUiState.update { it.copy(sources = listOf(src)) }
            store2.setEnabledAppModules(store2.uiState.value.enabledModules.copy(iptvVod = true))

            store2.openIptvVodPlayback(movieB)
            assertEquals(0L, store2.uiState.value.captionStyle.offsetMs)

            store2.openIptvVodPlayback(movieA)
            assertEquals(1750L, store2.uiState.value.captionStyle.offsetMs)

            // Clearing to 0 removes persisted override for Movie A
            store2.setVodCaptionOffsetMs(0L)
            assertEquals(0L, store2.uiState.value.captionStyle.offsetMs)
        }
    }
}
