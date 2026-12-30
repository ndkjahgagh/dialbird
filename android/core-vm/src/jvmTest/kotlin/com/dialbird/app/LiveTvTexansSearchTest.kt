package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmStorePlatformHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvTexansSearchTest {

    private class NoOpPlaybackEngine : PlaybackEngine {
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun stop() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = null
            override fun durationMs(): Long? = null
        }
        override fun releaseSlot(slotId: Int) = Unit
        override fun releaseAll() = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
    }

    private suspend fun withStore(
        autoStartStartupLoads: Boolean = false,
        seedDb: suspend (DialbirdDatabase) -> Unit = {},
        block: suspend (DialbirdStore, DialbirdDatabase, PlaybackEngine) -> Unit,
    ) {
        val dir: File = Files.createTempDirectory("dialbird-texans-search-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("dialbird.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dialbird-texans-search-main")
        Dispatchers.setMain(mainDisp)
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val engine = NoOpPlaybackEngine()
        val offlineOkClient = OkHttpClient.Builder().addInterceptor { throw IOException("Offline test") }.build()
        var store: DialbirdStore? = null
        try {
            seedDb(db)
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("mod_iptv_live", true)
                    putBoolean("mod_sports_hub", true)
                    putBoolean("onboarding_completed", true)
                }
            }
            val secrets = InMemorySecretStore()
            val httpClient = IptvHttpClient(offlineOkClient)
            val espn = object : EspnFetcher {
                override suspend fun fetchMyTeamsAndLeague(
                    myTeams: List<MyTeamConfig>,
                    targetScoreboard: ScoreboardConfig?,
                    allScoreboards: List<ScoreboardConfig>,
                    forceRefresh: Boolean,
                    enabledLeagues: Set<String>,
                ) = EspnFetchSnapshot(
                    scoreboardEventsByLeague = emptyMap(),
                    teamSchedules = emptyMap(),
                    allEvents = emptyList(),
                    scoresStale = false,
                    lastSuccessEpochSec = 0.0,
                )
            }
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = secrets,
                smbSecretStore = secrets,
                jellyfinSecretStore = secrets,
                plexSecretStore = secrets,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = JvmStorePlatformHost(),
                espnFetcher = espn,
                httpClient = httpClient,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = autoStartStartupLoads,
            )
            store = created
            block(created, db, engine)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
                )
            } finally {
                offlineOkClient.shutdownForTest()
                dir.deleteRecursively()
                Dispatchers.resetMain()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    @Test
    fun favoritesOnlyFiltersBothDirectoryShelvesBeforeTheResultCap() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val source = PlaylistSourceEntity(
            id = "source", name = "Lineup", enabled = true, sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val channels = (10..59).map { n ->
            ChannelEntity(
                channelId = "feed-$n", sourceId = source.id, tvgId = "local", tvgIdLower = "local",
                title = "Station $n", streamRef = "https://example.invalid/$n", visibility = "visible",
            )
        }
        val program = EpgProgramEntity(
            sourceId = source.id, tvgIdLower = "local", title = "Finals",
            startEpochSec = now - 600L, endEpochSec = now + 3600L,
            normBlob = SmartChannelMapper.normalizeSearchBlob("Finals"),
        )
        withStore(autoStartStartupLoads = false, seedDb = { db ->
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(channels)
            db.epgProgramDao().insertBatch(listOf(program))
        }) { store, _, _ ->
            store.catalogProjection.reloadCatalogFromDb()
            withTimeout(10_000) { store.uiState.first { it.visibleChannels.size == channels.size } }
            val favorite = channels.last().channelId
            store.mutableUiState.update { it.copy(favoriteChannelIds = setOf(favorite)) }
            store.setDirectorySearchQuery("finals")
            suspend fun results() = withTimeout(10_000) {
                store.uiState.first { it.directorySearchQuery == "finals" && it.ftsSearchChannelIds != null }
            }
            val initial = results()
            assertEquals(30, initial.epgSearchResults.size)
            assertTrue(initial.epgSearchResults.none { it.channel.channelId == favorite })
            store.catalog.setDirectoryFavoritesOnly(true)
            val filtered = results()
            assertEquals(listOf(favorite), filtered.epgSearchResults.map { it.channel.channelId })
            assertEquals(listOf(favorite), filtered.liveNowSearchResults.map { it.channel.channelId })
            store.catalog.setDirectoryFavoritesOnly(false)
            assertEquals(30, results().epgSearchResults.size)
        }
    }

    @Test
    fun searchesAcrossMultipleLocalFeedsAndUsesDisplayTime() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val src = PlaylistSourceEntity(
            id = "provider", name = "Fixture", enabled = true, epgOffsetMinutes = -60,
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        fun station(id: String, key: String, name: String) = ChannelEntity(
            channelId = id, sourceId = src.id, tvgId = key, tvgIdLower = key,
            title = name, streamRef = "https://example.invalid/$id", visibility = "visible",
        )
        val channels = listOf(
            station("hd", "regional", "Local 11 HD"),
            station("sd", "regional", "Local 11 SD"),
            station("other", "national", "Sports 4"),
            station("later", "upcoming", "Local 5"),
            station("past", "old", "Sports 8"),
            station("hidden", "regional", "Hidden feed").copy(visibility = "hidden_pool"),
            station("generic", "generic", "Sports 9"),
        )
        fun game(key: String, title: String = "NFL Football", description: String = "", subtitle: String = "", delta: Long = 0) =
            EpgProgramEntity(
                sourceId = src.id, tvgIdLower = key, title = title,
                subtitle = subtitle, description = description,
                startEpochSec = now + 3300L + delta, endEpochSec = now + 5100L + delta,
                normBlob = SmartChannelMapper.normalizeSearchBlob(title),
            )
        val programs = listOf(
            game("regional", "Houston Texans vs. Indianapolis Colts"),
            game("national", description = "The Colts visit the Houston Texans."),
            game("upcoming", subtitle = "Houston Texans at Tennessee Titans", delta = 86400L),
            game("old", "Texans highlights", delta = -86400L),
            game("generic"),
        )
        withStore(autoStartStartupLoads = true, seedDb = { db ->
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(channels)
            db.epgProgramDao().insertBatch(programs)
        }) { store, _, _ ->
            withTimeout(10_000) { store.uiState.first { it.visibleChannels.size == 6 } }
            val q = "texans"
            val names = store.searchGuideChannels(q)
            val guide = store.searchGuidePrograms(q, includeCatchupDays = 7, limit = 150)
            val expected = listOf("hd", "other", "sd", "later")
            assertTrue(names.isEmpty())
            assertEquals(expected, guide.map { it.channel.channelId })
            assertTrue(guide.take(3).all { now in it.program.startEpochSec until it.program.endEpochSec })
            assertTrue(guide.last().program.startEpochSec > now)
            store.setDirectorySearchQuery(q)
            val state = withTimeout(10_000) {
                store.uiState.first { it.directorySearchQuery == q && it.ftsSearchChannelIds != null }
            }
            assertTrue(state.ftsSearchChannelIds!!.isEmpty())
            assertEquals(expected, state.epgSearchResults.map { it.channel.channelId })
            val partial = store.searchGuidePrograms("TeXaN", includeCatchupDays = 0, limit = 3)
            assertEquals(expected.take(3), partial.map { it.channel.channelId })
            // Exercise the actual catalog projection with the HD feed blocked.
            store.mutableUiState.update {
                it.copy(
                    parent = ParentRules(
                        enabled = true, unlocked = false, channels = setOf("hd"), lockReplays = true,
                    ),
                )
            }
            store.catalogProjection.reloadCatalogFromDb()
            val limited = store.searchGuidePrograms(q, includeCatchupDays = 7, limit = 150)
            val allowedIds = expected.drop(1)
            assertEquals(allowedIds, limited.map { it.channel.channelId })
            store.setDirectorySearchQuery("Texans")
            val filtered = withTimeout(10_000) {
                store.uiState.first { it.directorySearchQuery == "Texans" && it.ftsSearchChannelIds != null }
            }
            assertEquals(allowedIds, filtered.epgSearchResults.map { it.channel.channelId })
        }
    }

    @Test
    fun liveNowSearchCorroboratesSportsHubGenericEpgAndEnforcesParentalRules() = runBlocking {
        val now = System.currentTimeMillis() / 1000L
        val src = PlaylistSourceEntity(
            id = "provider", name = "Fixture", enabled = true, epgOffsetMinutes = -60,
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        fun station(id: String, key: String, name: String, heightPx: Int = 1080) = ChannelEntity(
            channelId = id, sourceId = src.id, tvgId = key, tvgIdLower = key,
            title = name, streamRef = "https://example.invalid/$id", visibility = "visible",
            heightPx = heightPx,
        )
        val channels = listOf(
            station("hd", "regional", "Local 11 HD", heightPx = 1080),
            station("sd", "regional", "Local 11 SD", heightPx = 480),
            station("other", "national", "Sports 4", heightPx = 720),
            station("later", "upcoming", "Local 5", heightPx = 1080),
            station("hidden", "regional", "Hidden feed").copy(visibility = "hidden_pool"),
            station("generic", "generic", "Sports 9", heightPx = 1080),
        )
        fun gameProg(key: String, title: String = "NFL Football", description: String = "", subtitle: String = "", delta: Long = 0) =
            EpgProgramEntity(
                sourceId = src.id, tvgIdLower = key, title = title,
                subtitle = subtitle, description = description,
                startEpochSec = now + 3300L + delta, endEpochSec = now + 5100L + delta,
                normBlob = SmartChannelMapper.normalizeSearchBlob(title),
            )
        val programs = listOf(
            gameProg("regional", "Houston Texans vs. Indianapolis Colts"),
            gameProg("national", description = "The Colts visit the Houston Texans."),
            gameProg("upcoming", subtitle = "Houston Texans at Tennessee Titans", delta = 86400L),
            gameProg("generic", "NFL Football"),
        )
        val liveSportsGame = GameEventItem(
            gameId = "nfl-hou-ind",
            league = "nfl",
            leagueLabel = "NFL",
            title = "Houston Texans vs. Indianapolis Colts",
            shortTitle = "HOU vs IND",
            startTs = now - 600L,
            isLive = true,
            isCompleted = false,
            homeTeam = TeamCompetitor(name = "Houston Texans", shortName = "Texans", abbreviation = "HOU"),
            awayTeam = TeamCompetitor(name = "Indianapolis Colts", shortName = "Colts", abbreviation = "IND"),
            feeds = listOf(
                GameFeedOption(
                    channelId = "hd",
                    sourceId = src.id,
                    title = "Local 11 HD",
                    carriageConfidence = "verified_event",
                    rankTier = 1,
                    heightPx = 1080,
                ),
                GameFeedOption(
                    channelId = "generic",
                    sourceId = src.id,
                    title = "Sports 9",
                    carriageConfidence = "verified_event",
                    rankTier = 2,
                    heightPx = 1080,
                ),
                GameFeedOption(
                    channelId = "hidden",
                    sourceId = src.id,
                    title = "Hidden feed",
                    carriageConfidence = "verified_event",
                    rankTier = 1,
                ),
            ),
        )
        withStore(autoStartStartupLoads = false, seedDb = { db ->
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(channels)
            db.epgProgramDao().insertBatch(programs)
        }) { store, _, _ ->
            store.catalogProjection.reloadCatalogFromDb()
            withTimeout(10_000) { store.uiState.first { it.visibleChannels.size == 5 } }
            store.mutableUiState.update { it.copy(games = listOf(liveSportsGame)) }

            val liveHits = store.searchLiveNowMatches("Texans")
            val hitIds = liveHits.map { it.channel.channelId }
            // All 3 EPG-live feeds (separate HD + SD + alternate) PLUS Sports-corroborated generic "NFL Football" channel!
            assertEquals(setOf("hd", "sd", "other", "generic"), hitIds.toSet())
            assertFalse("Hidden feed must never appear even if referenced by Sports Hub", "hidden" in hitIds)
            assertFalse("Upcoming-only channel must not appear in Live Now", "later" in hitIds)

            val genericHit = liveHits.first { it.channel.channelId == "generic" }
            assertEquals(LiveSearchMatchKind.SPORTS_VERIFIED_LIVE, genericHit.matchKind)
            assertTrue(genericHit.isVerifiedLiveGame)
            assertEquals("HOU vs IND", genericHit.verifiedGameLabel)

            val hdHit = liveHits.first { it.channel.channelId == "hd" }
            assertEquals(LiveSearchMatchKind.EPG_LIVE, hdHit.matchKind)
            assertTrue(hdHit.isVerifiedLiveGame)

            // Directory search populates liveNowSearchResults as well.
            store.setDirectorySearchQuery("Texans")
            val dirState = withTimeout(10_000) {
                store.uiState.first { it.directorySearchQuery == "Texans" && it.ftsSearchChannelIds != null }
            }
            assertEquals(setOf("hd", "sd", "other", "generic"), dirState.liveNowSearchResults.map { it.channel.channelId }.toSet())

            // Parental lock on "generic" AND "hd" must exclude both even when Sports Hub lists them.
            store.mutableUiState.update {
                it.copy(
                    parent = ParentRules(
                        enabled = true, unlocked = false, channels = setOf("hd", "generic"), lockReplays = true,
                    ),
                )
            }
            store.catalogProjection.reloadCatalogFromDb()
            val restrictedLive = store.searchLiveNowMatches("Texans")
            assertEquals(setOf("sd", "other"), restrictedLive.map { it.channel.channelId }.toSet())
        }
    }
}
