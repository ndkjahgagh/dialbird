package com.dialbird.app.vm

import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/** What the sports controller needs from MainViewModel. Never called during construction. */
interface SportsHost {
    /** The VM's isHostForeground field. */
    fun isHostForeground(): Boolean
    /** catalogProjectionGen.get() */
    fun catalogGen(): Long
    /** The VM's queryChannelPrograms(candidates, windowStartSec, windowEndSec) (Room read, called off-Main). */
    fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>>
    fun scheduleTvHomeChannelSync()
    fun reclassifyLocalChannelsAsync()
}

/**
 * Sports: the config bundle bootstrap, ESPN fetch, match recomputation into games/myTeams, the
 * 60 s live ticker, the 45 s score-alert polling and dismissal, foreground gating,
 * league/subfilter selection and the onboarding region/metro/league toggles. Moved verbatim
 * from MainViewModel; dispatchers, the clock and the EPG revision are injectable with
 * production defaults equal to what the VM used.
 *
 * [catalogIndex] is written by the VM (rebuildEpgAndSportsIndex, applyParentRules) and read
 * off-Main, so it stays @Volatile here; so do [sportsForeground] and the matcher caches.
 */
class SportsController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: SportsHost,
    private val sportsConfigLoader: SportsConfigLoader,
    private val feedHealthStore: FeedHealthStore,
    private val store: SportsTeamStore,
    private val prefs: SportsPrefs,
    private val espnClient: EspnFetcher,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clock: () -> Long = { vmCurrentTimeMs() },
    private val epgRevision: () -> Long = { SyncRepository.epgRevision.value },
) : DomainController(parent) {
    private data class SportsMatchEnv(
        val catalogGen: Long,
        val epgRev: Long,
        val replaysGen: Long,
        val teamsHash: Int,
        val healthSnapshot: Map<String, Pair<Int, Int>>,
    )
    private data class SportsMatchGameKey(
        val gameId: String,
        val league: String,
        val startTs: Long,
        val isCompleted: Boolean,
        val title: String,
        val shortTitle: String,
        val homeId: String,
        val homeName: String,
        val awayId: String,
        val awayName: String,
        val broadcasts: List<String>,
    )
    private val sportsReplaysGen = VmAtomicLong(0L)
    private val sportsMatchCacheRef = VmAtomicReference<Pair<SportsMatchEnv, SynchronizedVmMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>>?>(null)
    @Volatile private var cachedEffectiveDmaDirectory: Map<String, Map<String, List<String>>> = emptyMap()
    @Volatile private var cachedSportsMatcherKey: Int = 0
    @Volatile private var cachedSportsMatcher: SportsChannelMatcher? = null

    private var sportsBundle: SportsConfigBundle = SportsConfigBundle()
    private var lastEspnSnapshot: EspnFetchSnapshot? = null
    /** The sports catalogue index (failover peers, matching). Written by the VM, read off-Main. */
    @Volatile var catalogIndex: SportsChannelMatcher.CatalogIndex? = null

    private var sportsJob: Job? = null
    private var sportsMatchJob: Job? = null
    @Volatile private var sportsForeground = true
    private val scoreAlertMonitor = ScoreAlertMonitor()
    private var scoreAlertDismissJob: Job? = null
    private var scoreAlertPollJob: Job? = null
    private var liveSportsTickerJob: Job? = null

    /** sportsReplaysGen.incrementAndGet() (replays observer). */
    fun bumpReplaysGen() {
        sportsReplaysGen.incrementAndGet()
    }

    /** sportsMatchCacheRef.set(null) (catalogue projection, parental rules). */
    fun invalidateMatchCache() {
        sportsMatchCacheRef.set(null)
    }

    /** sportsMatchJob?.cancel() (parental rules). */
    fun cancelMatchJob() {
        sportsMatchJob?.cancel()
    }

    /** selectSection leaving SPORTS. */
    fun stopLiveTicker() {
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = null
    }

    /**
     * The sports half of the VM's init seeding coroutine: seeds teams, builds the DMA directory
     * and publishes leagues/regions/metros. The VM then schedules the periodic sync, refreshes
     * sports data and runs maybeSyncOnLaunch, in that order, as before.
     */
    suspend fun bootstrap() {
        sportsBundle = store.seedTeams()
        cachedEffectiveDmaDirectory = withContext(defaultDispatcher) {
            sportsConfigLoader.buildEffectiveDmaDirectory(sportsBundle)
        }
        cachedSportsMatcher = null
        val leagues = sportsBundle.scoreboards.map { LeagueMeta(it.key, it.label) }
        val regions = sportsBundle.regions.map { it.region }.filter { it.isNotBlank() }.distinct()
        val curEnabledLeagues = ui.value.enabledLeagues
        val effectiveLeagues = if (!prefs.hasEnabledLeagues()) {
            leagues.map { it.key }.toSet()
        } else {
            curEnabledLeagues
        }
        val defaultLeague = effectiveLeagues.firstOrNull() ?: "all"
        ui.update {
            it.copy(
                availableRegions = regions,
                availableMetros = sportsBundle.regions,
                availableLeagues = leagues,
                enabledLeagues = effectiveLeagues,
                selectedLeague = if (it.selectedLeague == "all" || it.selectedLeague in effectiveLeagues) it.selectedLeague else defaultLeague,
            )
        }
    }

    fun toggleRegionSelection(region: String) {
        val current = ui.value.selectedRegions.toMutableSet()
        val wasSelected = region in current
        if (wasSelected) current.remove(region) else current.add(region)
        val regionMetros = ui.value.availableMetros.filter { it.region == region }.map { it.key }.toSet()
        val updatedMetros = ui.value.selectedMetros.toMutableSet()
        if (wasSelected) updatedMetros.removeAll(regionMetros) else updatedMetros.addAll(regionMetros)

        prefs.putRegionsAndMetros(current, updatedMetros)
        ui.update { it.copy(selectedRegions = current, selectedMetros = updatedMetros) }
        host.reclassifyLocalChannelsAsync()
    }

    fun toggleMetroSelection(metroKey: String) {
        val updatedMetros = ui.value.selectedMetros.toMutableSet()
        val added = updatedMetros.add(metroKey)
        if (!added) updatedMetros.remove(metroKey)
        val metroObj = ui.value.availableMetros.firstOrNull { it.key == metroKey }
        val updatedRegions = ui.value.selectedRegions.toMutableSet()
        if (metroObj != null && metroObj.region.isNotBlank()) {
            val regionMetros = ui.value.availableMetros
                .filter { it.region == metroObj.region }
                .map { it.key }
            if (added && regionMetros.all { it in updatedMetros }) {
                updatedRegions.add(metroObj.region)
            } else if (!added) {
                updatedRegions.remove(metroObj.region)
            }
        }
        prefs.putRegionsAndMetros(updatedRegions, updatedMetros)
        ui.update { it.copy(selectedRegions = updatedRegions, selectedMetros = updatedMetros) }
        host.reclassifyLocalChannelsAsync()
    }

    fun toggleLeagueSelection(leagueKey: String) {
        val updated = ui.value.enabledLeagues.toMutableSet()
        if (!updated.add(leagueKey)) updated.remove(leagueKey)
        setEnabledLeagues(updated)
    }

    fun setEnabledLeagues(leagues: Set<String>) {
        prefs.putEnabledLeagues(leagues)
        ui.update { cur ->
            val nextSelected = if (cur.selectedLeague in leagues || cur.selectedLeague == "all") {
                cur.selectedLeague
            } else {
                leagues.firstOrNull() ?: "all"
            }
            cur.copy(enabledLeagues = leagues, selectedLeague = nextSelected)
        }
        recomputeMatchedSports()
        if (ui.value.activeSection == NavSection.SPORTS) refreshSportsData()
    }

    fun selectLeague(leagueKey: String) {
        ui.update { it.copy(selectedLeague = leagueKey) }
        refreshSportsData(force = false)
    }

    fun selectSubfilter(subfilter: String) {
        ui.update { it.copy(selectedSubfilter = subfilter) }
        recomputeMatchedSports()
    }

    fun toggleMyTeamEnabled(teamKey: String, enabled: Boolean) {
        scope.launch(ioDispatcher) {
            store.setTeamEnabled(teamKey, enabled)
        }
    }

    private fun isScoreAlertPollingEligible(): Boolean {
        val st = ui.value
        return host.isHostForeground() && st.scoreAlertsEnabled && st.singlePlayer.isSinglePlayerOpen && !st.parent.restricted
    }

    fun updateScoreAlertPolling() {
        if (!isScoreAlertPollingEligible()) {
            scoreAlertPollJob?.cancel()
            scoreAlertPollJob = null
            if (ui.value.parent.restricted) {
                resetScoreAlertsForRestriction()
            } else if (!ui.value.singlePlayer.isSinglePlayerOpen) {
                scoreAlertMonitor.reset()
                if (ui.value.activeScoreAlert != null) {
                    ui.update { it.copy(activeScoreAlert = null) }
                }
            }
            return
        }
        if (scoreAlertPollJob?.isActive == true) return
        scoreAlertPollJob = scope.launch {
            while (isActive && isScoreAlertPollingEligible()) {
                refreshSportsData(force = false)
                delay(45_000L)
            }
        }
    }

    /**
     * Parental restriction is in force: drop every score baseline (and any pending/visible alert)
     * so a score change that happened while sports content was locked can never surface as an
     * alert once the restriction is lifted, even inside the cooldown/stale window. The first
     * evaluation after unlocking re-seeds silently. Called from [updateScoreAlertPolling] (which
     * the VM's applyParentRules invokes) and from every match recompute while restricted.
     */
    fun resetScoreAlertsForRestriction() {
        scoreAlertMonitor.reset()
        scoreAlertDismissJob?.cancel()
        scoreAlertDismissJob = null
        if (ui.value.activeScoreAlert != null) {
            ui.update { it.copy(activeScoreAlert = null) }
        }
    }

    fun setScoreAlertsEnabled(enabled: Boolean) {
        prefs.putScoreAlertsEnabled(enabled)
        scoreAlertMonitor.reset()
        scoreAlertDismissJob?.cancel()
        ui.update { it.copy(scoreAlertsEnabled = enabled, activeScoreAlert = null) }
        updateScoreAlertPolling()
    }

    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        prefs.putScoreAlertsSpoilerSafe(spoilerSafe)
        ui.update { it.copy(scoreAlertsSpoilerSafe = spoilerSafe) }
    }

    fun dismissScoreAlert() {
        scoreAlertDismissJob?.cancel()
        ui.update { it.copy(activeScoreAlert = null) }
    }

    fun setSportsForeground(foreground: Boolean) {
        sportsForeground = foreground
        if (!foreground) {
            sportsJob?.cancel()
            sportsMatchJob?.cancel()
            liveSportsTickerJob?.cancel()
            updateScoreAlertPolling()
        } else {
            if (ui.value.activeSection == NavSection.SPORTS) {
                startLiveSportsTicker()
                refreshSportsData()
            }
            updateScoreAlertPolling()
        }
    }

    fun startLiveSportsTicker() {
        if (!sportsForeground) return
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = scope.launch {
            while (true) {
                delay(60_000L)
                if (ui.value.activeSection == NavSection.SPORTS && !ui.value.singlePlayer.isSinglePlayerOpen) {
                    refreshSportsData(force = false)
                }
            }
        }
    }

    fun refreshSportsData(force: Boolean = false) {
        if (!sportsForeground && !isScoreAlertPollingEligible()) return
        sportsJob?.cancel()
        sportsJob = scope.launch {
            val enabledTeamConfigs = withContext(ioDispatcher) { store.getEnabledTeams() }
                .map { sportsConfigLoader.entityToConfig(it) }
            val leagueKey = ui.value.selectedLeague
            val enabledLeagueSet = ui.value.enabledLeagues
            val targetSb = if (leagueKey == "all" || isScoreAlertPollingEligible()) {
                null
            } else {
                sportsBundle.scoreboards.firstOrNull { it.key == leagueKey }
            }
            val snap = espnClient.fetchMyTeamsAndLeague(
                myTeams = enabledTeamConfigs,
                targetScoreboard = targetSb,
                allScoreboards = sportsBundle.scoreboards,
                forceRefresh = force,
                enabledLeagues = enabledLeagueSet,
            )
            ensureActive()
            lastEspnSnapshot = snap
            recomputeMatchedSports()
        }
    }

    fun recomputeMatchedSports() {
        sportsMatchJob?.cancel()
        val snap = lastEspnSnapshot ?: return
        val idx = catalogIndex
        val teamEntities = ui.value.myTeamEntities.filter { it.enabled }
        val teamConfigs = teamEntities.map { sportsConfigLoader.entityToConfig(it) }

        sportsMatchJob = scope.launch(ioDispatcher) {
            val effDma = cachedEffectiveDmaDirectory.ifEmpty {
                sportsConfigLoader.buildEffectiveDmaDirectory(sportsBundle).also { cachedEffectiveDmaDirectory = it }
            }
            val teamsKey = teamConfigs.hashCode()
            val matcher = cachedSportsMatcher?.takeIf { cachedSportsMatcherKey == teamsKey }
                ?: SportsChannelMatcher(
                    myTeams = teamConfigs,
                    dmaDirectory = effDma,
                    feedHealthStore = feedHealthStore,
                    allMetros = sportsBundle.regions,
                ).also {
                    cachedSportsMatcherKey = teamsKey
                    cachedSportsMatcher = it
                }
            val nowMs = clock()
            val nowSec = nowMs / 1000L

            val leagueKey = ui.value.selectedLeague
            val enabledLeagueSet = ui.value.enabledLeagues
            val subfilter = ui.value.selectedSubfilter
            val env = SportsMatchEnv(
                catalogGen = host.catalogGen(),
                epgRev = epgRevision(),
                replaysGen = sportsReplaysGen.get(),
                teamsHash = teamsKey,
                healthSnapshot = feedHealthStore.healthSnapshot(nowMs),
            )
            val cachePair = sportsMatchCacheRef.get()
            val activeCache = if (cachePair != null && cachePair.first == env) {
                cachePair.second
            } else {
                SynchronizedVmMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>().also {
                    sportsMatchCacheRef.set(env to it)
                }
            }
            val matched = HashMap<String, GameEventItem>()
            fun enrich(game: GameEventItem): GameEventItem {
                ensureActive()
                if (idx == null) return game
                return matched.getOrPut(game.gameId) {
                    val gameKey = SportsMatchGameKey(
                        gameId = game.gameId,
                        league = game.league,
                        startTs = game.startTs,
                        isCompleted = game.isCompleted,
                        title = game.title,
                        shortTitle = game.shortTitle,
                        homeId = game.homeTeam.espnId,
                        homeName = game.homeTeam.name,
                        awayId = game.awayTeam.espnId,
                        awayName = game.awayTeam.name,
                        broadcasts = game.broadcastNetworks,
                    )
                    val attachment = activeCache[gameKey] ?: matcher.matchFeeds(game, idx, nowMs) { candidates ->
                        host.queryChannelPrograms(candidates, game.startTs - 1800L, game.startTs + 14_400L)
                    }.also { computed ->
                        if (activeCache.size > 400) activeCache.clear()
                        activeCache[gameKey] = computed
                    }
                    attachment.applyTo(game)
                }
            }
            val rawLeagueEvents = if (leagueKey == "all") {
                snap.allEvents.filter { it.league in enabledLeagueSet }
            } else {
                snap.scoreboardEventsByLeague[leagueKey].orEmpty()
            }
            val filteredEvents = rawLeagueEvents.filter { g ->
                if (g.league == "cfb") {
                    when (subfilter) {
                        "top25" -> g.isTop25
                        "sec" -> g.isSec
                        "live" -> g.isLive
                        else -> true
                    }
                } else {
                    true
                }
            }
            val enrichedGames = filteredEvents.map { g ->
                enrich(g)
            }

            val teamCards = teamConfigs.map { mt ->
                val sched = snap.teamSchedules[mt.key].orEmpty()
                val relevant = sched.filter { g ->
                    !g.isCompleted || (nowSec - g.startTs) <= 7L * 86_400L
                }.map { g ->
                    enrich(g)
                }
                val live = relevant.firstOrNull { it.isLive && !it.isCompleted }
                val upcoming = relevant.filter { !it.isLive }
                val next = upcoming.firstOrNull { !it.isCompleted } ?: upcoming.firstOrNull()
                MyTeamCard(
                    key = mt.key,
                    displayName = mt.displayName,
                    shortName = mt.shortName,
                    badgeCode = mt.badgeCode,
                    primaryColor = mt.primaryColor,
                    accentColor = mt.accentColor,
                    liveGame = live,
                    nextGame = next,
                    upcoming14d = upcoming.take(14),
                )
            }

            withContext(mainImmediate) {
                val curSt = ui.value
                val enabledTeamKeys = teamConfigs.mapTo(HashSet()) { it.key }
                val scoreAlert = if (curSt.scoreAlertsEnabled && curSt.singlePlayer.isSinglePlayerOpen && !curSt.parent.restricted && enabledTeamKeys.isNotEmpty()) {
                    val alertCandidates = (enrichedGames + teamCards.mapNotNull { it.liveGame } + snap.allEvents).distinctBy { it.gameId }
                    scoreAlertMonitor.evaluate(
                        games = alertCandidates,
                        enabled = true,
                        myTeamKeys = enabledTeamKeys,
                        spoilerSafe = curSt.scoreAlertsSpoilerSafe,
                    )
                } else {
                    if (curSt.parent.restricted) {
                        // Keep the monitor baseline-free while locked (see resetScoreAlertsForRestriction).
                        scoreAlertMonitor.reset()
                        scoreAlertDismissJob?.cancel()
                    }
                    null
                }
                val keepPrevAlert = !curSt.parent.restricted
                ui.update {
                    it.copy(
                        games = enrichedGames,
                        myTeams = teamCards,
                        scoresStale = snap.scoresStale,
                        hasLoadedScoresOnce = true,
                        lastScoresRefreshEpochSec = snap.lastSuccessEpochSec,
                        unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(nowMs),
                        activeScoreAlert = scoreAlert ?: if (keepPrevAlert) it.activeScoreAlert else null,
                    )
                }
                if (scoreAlert != null) {
                    scoreAlertDismissJob?.cancel()
                    scoreAlertDismissJob = scope.launch {
                        delay(6_000L)
                        ui.update { st -> if (st.activeScoreAlert === scoreAlert) st.copy(activeScoreAlert = null) else st }
                    }
                }
                host.scheduleTvHomeChannelSync()
            }
        }
    }
}
