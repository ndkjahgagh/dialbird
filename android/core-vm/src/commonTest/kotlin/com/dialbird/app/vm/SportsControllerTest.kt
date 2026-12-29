package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SportsControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun tearDown() { Dispatchers.resetMain() }

    @Test fun finalScoresEvictOnlyMatchingLiveSummaries() {
        val live = com.dialbird.app.sports.GameBoxScore("nba_1", "1", "nba", "4th")
        val other = live.copy(gameId = "nba_2", espnEventId = "2")
        val final = com.dialbird.app.sports.GameBoxScore("nba_3", "3", "nba", "Final")
        val state = com.dialbird.app.SportsHubUiState(
            boxScoresByEventId = mapOf("1" to live, "2" to other, "3" to final), activeBoxScore = live,
        )
        val completed = listOf("nba_1", "nba_3").map {
            com.dialbird.app.sports.GameEventItem(gameId = it, isCompleted = true)
        }
        val refreshed = state.invalidateFinishedGames(completed)
        assertNull(refreshed.activeBoxScore)
        assertEquals(mapOf("2" to other, "3" to final), refreshed.boxScoresByEventId)
    }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : SportsHost {
        var foreground = true
        var tvHomeSyncs = 0
        var reclassifies = 0
        override fun isHostForeground(): Boolean = foreground
        override fun catalogGen(): Long = 1L
        override fun queryChannelPrograms(
            channels: List<ChannelEntity>,
            windowStartSec: Long,
            windowEndSec: Long,
        ): Map<String, List<EpgProgramEntity>> = emptyMap()
        override fun scheduleTvHomeChannelSync() { tvHomeSyncs++ }
        override fun reclassifyLocalChannelsAsync() { reclassifies++ }
    }

    private class FakePrefs(var hasLeagues: Boolean = false) : SportsPrefs {
        var alertsEnabled: Boolean? = null
        var spoilerSafe: Boolean? = null
        var regionsAndMetros: Pair<Set<String>, Set<String>>? = null
        var leagues: Set<String>? = null
        var poisonedEmptyLeagues: Boolean = false
        var repairCalls: Int = 0
        override fun hasEnabledLeagues(): Boolean = hasLeagues
        override fun repairEmptyEnabledLeaguesOnce(): Boolean {
            repairCalls++
            if (!poisonedEmptyLeagues) return false
            poisonedEmptyLeagues = false
            hasLeagues = false
            return true
        }
        override fun putScoreAlertsEnabled(enabled: Boolean) { alertsEnabled = enabled }
        override fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean) { this.spoilerSafe = spoilerSafe }
        override fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>) { regionsAndMetros = regions to metros }
        override fun putEnabledLeagues(leagues: Set<String>) { this.leagues = leagues }
    }

    private class FakeStore(var bundle: SportsConfigBundle = SportsConfigBundle()) : SportsTeamStore {
        var enabledTeams: List<MyTeamEntity> = emptyList()
        val setCalls = mutableListOf<Pair<String, Boolean>>()
        override suspend fun seedTeams(): SportsConfigBundle = bundle
        override suspend fun getEnabledTeams(): List<MyTeamEntity> = enabledTeams
        override suspend fun setTeamEnabled(teamKey: String, enabled: Boolean) { setCalls += teamKey to enabled }
    }

    private data class FetchCall(
        val myTeams: List<MyTeamConfig>,
        val target: ScoreboardConfig?,
        val force: Boolean,
        val enabledLeagues: Set<String>,
    )

    private class FakeEspn : EspnFetcher {
        val calls = mutableListOf<FetchCall>()
        var snapshot = snap()
        override suspend fun fetchMyTeamsAndLeague(
            myTeams: List<MyTeamConfig>,
            targetScoreboard: ScoreboardConfig?,
            allScoreboards: List<ScoreboardConfig>,
            forceRefresh: Boolean,
            enabledLeagues: Set<String>,
        ): EspnFetchSnapshot {
            calls += FetchCall(myTeams, targetScoreboard, forceRefresh, enabledLeagues)
            return snapshot
        }
    }

    private class Env(
        val ui: FakeUi,
        val host: FakeHost,
        val prefs: FakePrefs,
        val store: FakeStore,
        val espn: FakeEspn,
        val parentScope: CoroutineScope,
        val controller: SportsController,
    )

    private fun TestScope.env(
        initial: MainUiState = MainUiState(),
        bundle: SportsConfigBundle = SportsConfigBundle(),
        hasLeaguesPref: Boolean = false,
    ): Env {
        val ui = FakeUi(initial)
        val host = FakeHost()
        val prefs = FakePrefs(hasLeaguesPref)
        val store = FakeStore(bundle)
        val espn = FakeEspn()
        val parentScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val controller = SportsController(
            parent = parentScope,
            ui = ui,
            host = host,
            sportsConfigLoader = SportsConfigLoader(),
            feedHealthStore = FeedHealthStore(),
            store = store,
            prefs = prefs,
            espnClient = espn,
            ioDispatcher = dispatcher,
            defaultDispatcher = dispatcher,
            mainImmediate = dispatcher,
            clock = { 1_700_000_000_000L },
            epgRevision = { 0L },
        )
        return Env(ui, host, prefs, store, espn, parentScope, controller)
    }

    private fun Env.close() = parentScope.cancel()

    private val nfl = ScoreboardConfig(key = "nfl", label = "NFL", sportPath = "football/nfl")
    private val nba = ScoreboardConfig(key = "nba", label = "NBA", sportPath = "basketball/nba")
    private val metros = listOf(
        MetroRegionConfig(key = "nyc", displayName = "New York", region = "Northeast"),
        MetroRegionConfig(key = "bos", displayName = "Boston", region = "Northeast"),
        MetroRegionConfig(key = "lax", displayName = "Los Angeles", region = "West"),
    )
    private val bundle = SportsConfigBundle(regions = metros, scoreboards = listOf(nfl, nba))

    private fun team(key: String, enabled: Boolean = true) =
        MyTeamEntity(teamKey = key, displayName = key.uppercase(), shortName = key, badgeCode = key, enabled = enabled)

    private fun game(
        id: String,
        league: String,
        live: Boolean = false,
        completed: Boolean = false,
        startTs: Long = 1_700_000_000L,
        myTeams: List<String> = emptyList(),
        home: String = "",
        away: String = "",
        top25: Boolean = false,
    ) = GameEventItem(
        gameId = id,
        league = league,
        isLive = live,
        isCompleted = completed,
        startTs = startTs,
        myTeamKeys = myTeams,
        homeTeam = TeamCompetitor(espnId = "h$id", name = "Home", abbreviation = "HOM", score = home),
        awayTeam = TeamCompetitor(espnId = "a$id", name = "Away", abbreviation = "AWY", score = away),
        isTop25 = top25,
    )

    @Test
    fun bootstrapWithoutLeaguePrefEnablesAllLeaguesAndPublishesRegions() = runTest(dispatcher) {
        val e = env(bundle = bundle)
        e.controller.bootstrap()
        val st = e.ui.value
        assertEquals(listOf(LeagueMeta("nfl", "NFL"), LeagueMeta("nba", "NBA")), st.availableLeagues)
        assertEquals(listOf("Northeast", "West"), st.availableRegions)
        assertEquals(metros, st.availableMetros)
        assertEquals(setOf("nfl", "nba"), st.enabledLeagues)
        assertEquals("all", st.selectedLeague)
        e.close()
    }

    @Test
    fun bootstrapWithLeaguePrefKeepsStateAndFallsBackSelectedLeague() = runTest(dispatcher) {
        val e = env(
            initial = MainUiState(enabledLeagues = setOf("nba"), selectedLeague = "nfl"),
            bundle = bundle,
            hasLeaguesPref = true,
        )
        e.controller.bootstrap()
        assertEquals(setOf("nba"), e.ui.value.enabledLeagues)
        assertEquals("nba", e.ui.value.selectedLeague)
        e.close()
    }

    @Test
    fun toggleRegionSelectsAndClearsItsMetros() = runTest(dispatcher) {
        val e = env(initial = MainUiState(availableMetros = metros))
        e.controller.toggleRegionSelection("Northeast")
        assertEquals(setOf("Northeast"), e.ui.value.selectedRegions)
        assertEquals(setOf("nyc", "bos"), e.ui.value.selectedMetros)
        assertEquals(setOf("Northeast") to setOf("nyc", "bos"), e.prefs.regionsAndMetros)
        assertEquals(1, e.host.reclassifies)
        e.controller.toggleRegionSelection("Northeast")
        assertTrue(e.ui.value.selectedRegions.isEmpty())
        assertTrue(e.ui.value.selectedMetros.isEmpty())
        assertEquals(2, e.host.reclassifies)
        e.close()
    }

    @Test
    fun toggleMetroCompletesAndBreaksItsRegion() = runTest(dispatcher) {
        val e = env(initial = MainUiState(availableMetros = metros))
        e.controller.toggleMetroSelection("nyc")
        assertTrue(e.ui.value.selectedRegions.isEmpty())
        e.controller.toggleMetroSelection("bos")
        assertEquals(setOf("Northeast"), e.ui.value.selectedRegions)
        assertEquals(setOf("nyc", "bos"), e.ui.value.selectedMetros)
        e.controller.toggleMetroSelection("nyc")
        assertTrue(e.ui.value.selectedRegions.isEmpty())
        assertEquals(setOf("bos"), e.ui.value.selectedMetros)
        assertEquals(emptySet<String>() to setOf("bos"), e.prefs.regionsAndMetros)
        assertEquals(3, e.host.reclassifies)
        e.close()
    }

    @Test
    fun setEnabledLeaguesPersistsFallsBackAndRefreshesOnlyOnSportsSection() = runTest(dispatcher) {
        val e = env(
            initial = MainUiState(
                availableLeagues = listOf(LeagueMeta("nfl", "NFL"), LeagueMeta("nba", "NBA")),
                enabledLeagues = setOf("nfl", "nba"),
                selectedLeague = "nfl",
            ),
        )
        e.controller.toggleLeagueSelection("nfl")
        runCurrent()
        assertEquals(setOf("nba"), e.prefs.leagues)
        assertEquals(setOf("nba"), e.ui.value.enabledLeagues)
        assertEquals("nba", e.ui.value.selectedLeague)
        assertTrue(e.espn.calls.isEmpty(), "no fetch outside the Sports section")

        e.ui.update { it.copy(activeSection = NavSection.SPORTS) }
        e.controller.setEnabledLeagues(setOf("nba", "nfl"))
        runCurrent()
        assertEquals("nba", e.ui.value.selectedLeague)
        assertEquals(1, e.espn.calls.size)
        e.close()
    }

    @Test
    fun leagueWritesAreIgnoredWhileNoLeaguesAreAvailable() = runTest(dispatcher) {
        // D-32: with no bundle (no leagues) "Select all" / "Clear" / a toggle must not persist an empty enabled_leagues.
        val e = env(initial = MainUiState(availableLeagues = emptyList()))
        e.controller.setEnabledLeagues(emptySet())
        e.controller.toggleLeagueSelection("nfl")
        runCurrent()
        assertEquals(null, e.prefs.leagues)
        assertTrue(e.ui.value.enabledLeagues.isEmpty())
        e.close()
    }

    @Test
    fun bootstrapRepairsPoisonedEmptyLeaguePrefToAllLeagues() = runTest(dispatcher) {
        val e = env(initial = MainUiState(enabledLeagues = emptySet()), bundle = bundle, hasLeaguesPref = true)
        e.prefs.poisonedEmptyLeagues = true
        e.controller.bootstrap()
        assertEquals(setOf("nfl", "nba"), e.ui.value.enabledLeagues)
        assertEquals(1, e.prefs.repairCalls)
        e.close()
    }

    @Test
    fun bootstrapWithoutBundleSkipsLeagueRepair() = runTest(dispatcher) {
        val e = env(initial = MainUiState(enabledLeagues = emptySet()), hasLeaguesPref = true)
        e.prefs.poisonedEmptyLeagues = true
        e.controller.bootstrap()
        assertEquals(0, e.prefs.repairCalls, "the repair must wait until leagues are actually available")
        assertTrue(e.ui.value.enabledLeagues.isEmpty())
        e.close()
    }

    @Test
    fun selectLeagueFetchesThatScoreboard() = runTest(dispatcher) {
        val e = env(bundle = bundle)
        e.controller.bootstrap()
        e.controller.selectLeague("nba")
        runCurrent()
        assertEquals("nba", e.ui.value.selectedLeague)
        assertEquals(nba, e.espn.calls.single().target)
        assertFalse(e.espn.calls.single().force)
        e.close()
    }

    @Test
    fun refreshWhileBackgroundedAndNotPollingDoesNothing() = runTest(dispatcher) {
        val e = env()
        e.controller.setSportsForeground(false)
        e.controller.refreshSportsData(force = true)
        runCurrent()
        assertTrue(e.espn.calls.isEmpty())
        e.close()
    }

    @Test
    fun refreshBuildsGamesAndTeamCards() = runTest(dispatcher) {
        val e = env(
            initial = MainUiState(
                enabledLeagues = setOf("nfl"),
                myTeamEntities = listOf(team("t1"), team("t2", enabled = false)),
            ),
        )
        e.store.enabledTeams = listOf(team("t1"))
        val live = game("g1", "nfl", live = true, myTeams = listOf("t1"))
        val upcoming = game("g2", "nfl", startTs = 1_700_100_000L, myTeams = listOf("t1"))
        val recent = game("recent", "nfl", completed = true, startTs = 1_700_000_000L - 86_400L)
        val oldDone = game("g3", "nfl", completed = true, startTs = 1_700_000_000L - 8L * 86_400L)
        e.espn.snapshot = snap(
            allEvents = listOf(live, game("x", "nba")),
            teamSchedules = mapOf("t1" to listOf(oldDone, recent, live, upcoming)),
            lastSuccessEpochSec = 42.0,
        )
        e.controller.refreshSportsData(force = true)
        runCurrent()
        val call = e.espn.calls.single()
        assertEquals(listOf("t1"), call.myTeams.map { it.key })
        assertNull(call.target, "all leagues fetches no single scoreboard")
        assertTrue(call.force)
        assertEquals(setOf("nfl"), call.enabledLeagues)

        val st = e.ui.value
        assertEquals(listOf("g1"), st.games.map { it.gameId }, "enabled leagues only")
        val card = st.myTeams.single()
        assertEquals("t1", card.key)
        assertEquals("g1", card.liveGame?.gameId)
        assertEquals("g2", card.nextGame?.gameId)
        assertEquals(listOf("g2"), card.upcoming14d.map { it.gameId })
        assertEquals(listOf("recent"), card.recentResults.map { it.gameId })
        assertTrue(st.hasLoadedScoresOnce)
        assertEquals(42.0, st.lastScoresRefreshEpochSec, 0.0)
        assertEquals(1, e.host.tvHomeSyncs)
        e.close()
    }

    @Test
    fun subfilterAppliesToCollegeFootballOnly() = runTest(dispatcher) {
        val e = env(initial = MainUiState(enabledLeagues = setOf("cfb", "nfl"), selectedSubfilter = "all"))
        e.espn.snapshot = snap(
            allEvents = listOf(
                game("c1", "cfb", top25 = true),
                game("c2", "cfb"),
                game("n1", "nfl"),
            ),
        )
        e.controller.refreshSportsData()
        runCurrent()
        assertEquals(listOf("c1", "c2", "n1"), e.ui.value.games.map { it.gameId })
        e.controller.selectSubfilter("top25")
        runCurrent()
        assertEquals("top25", e.ui.value.selectedSubfilter)
        assertEquals(listOf("c1", "n1"), e.ui.value.games.map { it.gameId })
        e.close()
    }

    @Test
    fun recomputeWithoutSnapshotIsNoOp() = runTest(dispatcher) {
        val e = env()
        e.controller.recomputeMatchedSports()
        runCurrent()
        assertFalse(e.ui.value.hasLoadedScoresOnce)
        assertEquals(0, e.host.tvHomeSyncs)
        e.close()
    }

    private fun alertState() = MainUiState(
        enabledLeagues = setOf("nfl"),
        scoreAlertsEnabled = true,
        singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true),
        myTeamEntities = listOf(team("t1")),
    )

    @Test
    fun scoreChangeRaisesAlertThatAutoDismissesAfterSixSeconds() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "0", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "first evaluation only seeds")

        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "7", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        val alert: LiveScoreAlert? = e.ui.value.activeScoreAlert
        assertNotNull(alert)
        assertEquals("g1", alert!!.gameId)
        advanceTimeBy(5_999L)
        runCurrent()
        assertNotNull(e.ui.value.activeScoreAlert)
        advanceTimeBy(2L)
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert)
        e.close()
    }

    @Test
    fun noAlertWhileRestricted() = runTest(dispatcher) {
        val e = env(initial = alertState().copy(parent = ParentRules(enabled = true)))
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "3")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert)
        e.close()
    }

    @Test
    fun dismissAndDisableClearAlert() = runTest(dispatcher) {
        val sample = LiveScoreAlert(gameId = "g", leagueLabel = "NFL", headline = "h", detail = "d")
        val e = env(initial = MainUiState(activeScoreAlert = sample, scoreAlertsEnabled = true))
        e.controller.dismissScoreAlert()
        assertNull(e.ui.value.activeScoreAlert)

        e.ui.update { it.copy(activeScoreAlert = sample) }
        e.controller.setScoreAlertsEnabled(false)
        assertEquals(false, e.prefs.alertsEnabled)
        assertFalse(e.ui.value.scoreAlertsEnabled)
        assertNull(e.ui.value.activeScoreAlert)

        e.controller.setScoreAlertsSpoilerSafe(true)
        assertEquals(true, e.prefs.spoilerSafe)
        assertTrue(e.ui.value.scoreAlertsSpoilerSafe)
        e.close()
    }

    @Test
    fun pollingRefreshesEvery45sWhileEligibleAndStopsWhenPlayerCloses() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        assertNull(e.espn.calls.single().target, "eligible polling fetches all scoreboards")
        advanceTimeBy(45_001L)
        runCurrent()
        assertEquals(2, e.espn.calls.size)
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(2, e.espn.calls.size, "an active poll is not restarted")

        val sample = LiveScoreAlert(gameId = "g", leagueLabel = "NFL", headline = "h", detail = "d")
        e.ui.update { it.copy(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = false), activeScoreAlert = sample) }
        e.controller.updateScoreAlertPolling()
        assertNull(e.ui.value.activeScoreAlert)
        advanceTimeBy(100_000L)
        runCurrent()
        assertEquals(2, e.espn.calls.size)
        e.close()
    }

    @Test
    fun pollingSuspendsWhenOnlyThePlayerWindowIsHidden() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        e.controller.setSportsForeground(false)
        advanceTimeBy(90_001L)
        assertEquals(1, e.espn.calls.size)
        e.controller.setSportsForeground(true)
        runCurrent()
        assertEquals(2, e.espn.calls.size)
        e.close()
    }

    @Test
    fun pollingNeedsHostForeground() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.host.foreground = false
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertTrue(e.espn.calls.isEmpty())
        e.close()
    }

    @Test
    fun foregroundOnSportsStartsTickerAndBackgroundStopsIt() = runTest(dispatcher) {
        val e = env(initial = MainUiState(activeSection = NavSection.SPORTS))
        e.controller.setSportsForeground(true)
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        advanceTimeBy(60_001L)
        runCurrent()
        assertEquals(2, e.espn.calls.size)

        e.controller.setSportsForeground(false)
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals(2, e.espn.calls.size)

        e.controller.startLiveSportsTicker()
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals(2, e.espn.calls.size, "ticker does not start while backgrounded")
        e.close()
    }

    @Test
    fun tickerSkipsWhilePlayerOpenAndStopLiveTickerCancels() = runTest(dispatcher) {
        val e = env(initial = MainUiState(activeSection = NavSection.SPORTS, singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true)))
        e.controller.startLiveSportsTicker()
        advanceTimeBy(60_001L)
        runCurrent()
        assertTrue(e.espn.calls.isEmpty())
        e.ui.update { it.copy(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = false)) }
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        e.controller.stopLiveTicker()
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        e.close()
    }

    @Test
    fun toggleMyTeamEnabledWritesStore() = runTest(dispatcher) {
        val e = env()
        e.controller.toggleMyTeamEnabled("t1", true)
        assertTrue(e.store.setCalls.isEmpty())
        runCurrent()
        assertEquals(listOf("t1" to true), e.store.setCalls)
        e.close()
    }

    @Test
    fun newerRefreshCancelsPendingOneAndParentCancelStopsAll() = runTest(dispatcher) {
        val e = env(initial = MainUiState(activeSection = NavSection.SPORTS, enabledLeagues = setOf("nfl")))
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl")))
        e.controller.refreshSportsData()
        e.controller.refreshSportsData()
        runCurrent()
        assertEquals(1, e.espn.calls.size)
        assertEquals(1, e.host.tvHomeSyncs)

        e.controller.startLiveSportsTicker()
        e.close()
        advanceTimeBy(180_000L)
        runCurrent()
        assertEquals(1, e.espn.calls.size)
    }

    @Test
    fun cancelMatchJobDropsPendingRecompute() = runTest(dispatcher) {
        val e = env(initial = MainUiState(enabledLeagues = setOf("nfl")))
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl")))
        e.controller.refreshSportsData()
        runCurrent()
        assertEquals(1, e.host.tvHomeSyncs)
        e.controller.invalidateMatchCache()
        e.controller.bumpReplaysGen()
        e.controller.recomputeMatchedSports()
        e.controller.cancelMatchJob()
        runCurrent()
        assertEquals(1, e.host.tvHomeSyncs)
        e.close()
    }

    // ---- Parental lock / unlock transitions ----

    @Test
    fun lockingStopsScoreAlertPollingAtTheNextTickAndUnlockingRestartsIt() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(1, e.espn.calls.size)

        e.ui.update { it.copy(parent = ParentRules(enabled = true)) }
        advanceTimeBy(45_001L)
        runCurrent()
        assertEquals(1, e.espn.calls.size, "the poll loop re-checks eligibility and exits while locked")
        advanceTimeBy(200_000L)
        runCurrent()
        assertEquals(1, e.espn.calls.size)

        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = true)) }
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(2, e.espn.calls.size, "unlocking restarts polling with an immediate fetch")
        advanceTimeBy(45_001L)
        runCurrent()
        assertEquals(3, e.espn.calls.size)
        e.close()
    }

    @Test
    fun scoreAlertsAreSuppressedWhileLockedAndReturnAfterUnlock() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "0", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "first evaluation only seeds")

        e.ui.update { it.copy(parent = ParentRules(enabled = true)) }
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "3", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "no alert while locked")

        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = true)) }
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "10", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "the first poll after unlocking re-seeds silently")

        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "17", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertEquals("g1", e.ui.value.activeScoreAlert?.gameId)
        e.close()
    }

    @Test
    fun scoreChangeMadeWhileRestrictedNeverAlertsAfterUnlock() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "0", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert)

        // Lock (the VM's applyParentRules ends with updateScoreAlertPolling).
        e.ui.update { it.copy(parent = ParentRules(enabled = true)) }
        e.controller.updateScoreAlertPolling()
        // The score changes while locked but no poll observes it.
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "7", away = "0")))

        // Unlock well inside the 15 s cooldown and 5 min stale window.
        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = true)) }
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertEquals(2, e.espn.calls.size)
        assertNull(e.ui.value.activeScoreAlert, "a change made while restricted must not alert after unlock")
        e.close()
    }

    @Test
    fun restrictingClearsAVisibleScoreAlert() = runTest(dispatcher) {
        val sample = LiveScoreAlert(gameId = "g", leagueLabel = "NFL", headline = "h", detail = "d")
        val e = env(initial = alertState().copy(activeScoreAlert = sample))
        e.ui.update { it.copy(parent = ParentRules(enabled = true)) }
        e.controller.updateScoreAlertPolling()
        assertNull(e.ui.value.activeScoreAlert)
        e.close()
    }

    @Test
    fun recomputeWhileRestrictedDropsBaselineAndVisibleAlert() = runTest(dispatcher) {
        val e = env(initial = alertState())
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "0", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()

        val sample = LiveScoreAlert(gameId = "g", leagueLabel = "NFL", headline = "h", detail = "d")
        e.ui.update { it.copy(parent = ParentRules(enabled = true), activeScoreAlert = sample) }
        e.espn.snapshot = snap(allEvents = listOf(game("g1", "nfl", live = true, myTeams = listOf("t1"), home = "3", away = "0")))
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "no alert is shown while restricted")

        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = true)) }
        e.controller.refreshSportsData()
        runCurrent()
        assertNull(e.ui.value.activeScoreAlert, "unchanged-since-lock score re-seeds, no alert")
        e.close()
    }

    @Test
    fun lockedPollingIsNotStartedByUpdateScoreAlertPolling() = runTest(dispatcher) {
        val e = env(initial = alertState().copy(parent = ParentRules(enabled = true)))
        e.controller.updateScoreAlertPolling()
        runCurrent()
        assertTrue(e.espn.calls.isEmpty())
        e.close()
    }

    private companion object {
        fun snap(
            allEvents: List<GameEventItem> = emptyList(),
            byLeague: Map<String, List<GameEventItem>> = emptyMap(),
            teamSchedules: Map<String, List<GameEventItem>> = emptyMap(),
            lastSuccessEpochSec: Double = 0.0,
        ) = EspnFetchSnapshot(
            scoreboardEventsByLeague = byLeague,
            teamSchedules = teamSchedules,
            allEvents = allEvents,
            scoresStale = false,
            lastSuccessEpochSec = lastSuccessEpochSec,
        )
    }
}
