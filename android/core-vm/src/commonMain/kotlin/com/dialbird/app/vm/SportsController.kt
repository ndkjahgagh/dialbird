package com.dialbird.app.vm

import com.dialbird.app.NavSection
import com.dialbird.app.SportsHubUiState
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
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
    /** Synchronous fallback for tests/fakes; production hosts implement [queryChannelProgramsAsync]. */
    fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = emptyMap()
    /** Suspend DB-backed EPG lookup used during off-Main sports matching without `runBlocking`. */
    suspend fun queryChannelProgramsAsync(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = queryChannelPrograms(channels, windowStartSec, windowEndSec)
    /** Slim sports-match EPG lookup (drops description/iconUrl, retains normBlob) (`M210`). */
    suspend fun queryChannelProgramsForSportsMatchAsync(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = queryChannelProgramsAsync(channels, windowStartSec, windowEndSec)
    fun scheduleTvHomeChannelSync()
    fun reclassifyLocalChannelsAsync()
    /** D02 / D07: Notifies DVR Auto-DVR rules when newly matched sports games are published. */
    fun onSportsMatchesUpdated() {}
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
    private val strings: Strings = KeyTokenStrings,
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
    private class BoundedLruMap<K, V>(initialMaxEntries: Int) {
        private val lock = SynchronizedObject()
        private var maxEntries: Int = initialMaxEntries.coerceAtLeast(1)
        private val entries = LinkedHashMap<K, V>(64)

        fun ensureCapacity(minEntries: Int) = synchronized(lock) {
            if (minEntries > maxEntries) {
                maxEntries = minEntries
            }
        }

        fun size(): Int = synchronized(lock) { entries.size }

        operator fun get(key: K): V? = synchronized(lock) {
            val existing = entries.remove(key) ?: return@synchronized null
            entries[key] = existing
            existing
        }

        operator fun set(key: K, value: V) {
            synchronized(lock) {
                entries.remove(key)
                entries[key] = value
                while (entries.size > maxEntries) {
                    val oldest = entries.keys.firstOrNull() ?: break
                    entries.remove(oldest)
                }
            }
        }
    }

    private class RowBoundedEpgCache(private val maxTotalRows: Int) {
        private val lock = SynchronizedObject()
        private val entries = LinkedHashMap<Pair<String, Long>, List<EpgProgramEntity>>(64)
        private var totalRows: Int = 0

        operator fun get(key: Pair<String, Long>): List<EpgProgramEntity>? = synchronized(lock) {
            val existing = entries.remove(key) ?: return@synchronized null
            entries[key] = existing
            existing
        }

        operator fun set(key: Pair<String, Long>, rows: List<EpgProgramEntity>) {
            synchronized(lock) {
                entries.remove(key)?.let { prev -> totalRows -= prev.size }
                entries[key] = rows
                totalRows += rows.size
                while (totalRows > maxTotalRows && entries.size > 1) {
                    val oldestKey = entries.keys.firstOrNull() ?: break
                    val removed = entries.remove(oldestKey) ?: break
                    totalRows -= removed.size
                }
            }
        }
    }

    private data class OnDemandEpgEnv(
        val catalogGen: Long,
        val epgRev: Long,
    )

    private val sportsReplaysGen = VmAtomicLong(0L)
    private val sportsMatchCacheRef = VmAtomicReference<Pair<SportsMatchEnv, BoundedLruMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>>?>(null)
    private val onDemandEpgCacheRef = VmAtomicReference<Pair<OnDemandEpgEnv, RowBoundedEpgCache>?>(null)
    @Volatile private var cachedEffectiveDmaDirectory: Map<String, Map<String, List<String>>> = emptyMap()
    @Volatile private var cachedSportsMatcherKey: Int = 0
    @Volatile private var cachedSportsMatcher: SportsChannelMatcher? = null

    @Volatile private var sportsBundle: SportsConfigBundle = SportsConfigBundle()
    @Volatile private var lastEspnSnapshot: EspnFetchSnapshot? = null
    private val matcherLock = SynchronizedObject()
    /** The sports catalogue index (failover peers, matching). Written by the VM, read off-Main. */
    @Volatile var catalogIndex: SportsChannelMatcher.CatalogIndex? = null

    private var sportsJob: Job? = null
    private var sportsMatchJob: Job? = null
    private val refreshGen = VmAtomicLong(0L)
    private val matchGen = VmAtomicLong(0L)
    @Volatile private var sportsForeground = true
    private val scoreAlertMonitor = ScoreAlertMonitor()
    private var scoreAlertDismissJob: Job? = null
    private var scoreAlertPollJob: Job? = null
    private var liveSportsTickerJob: Job? = null
    private var standingsJob: Job? = null
    private var boxScoreJob: Job? = null
    private val standingsGen = VmAtomicLong(0L)
    private val boxScoreGen = VmAtomicLong(0L)

    internal val replaysGeneration: Long get() = sportsReplaysGen.get()

    /** sportsReplaysGen.incrementAndGet() (replays observer). */
    fun bumpReplaysGen() {
        sportsReplaysGen.incrementAndGet()
    }

    /** sportsMatchCacheRef.set(null) (catalogue projection, parental rules). */
    fun invalidateMatchCache() {
        sportsMatchCacheRef.set(null)
        onDemandEpgCacheRef.set(null)
    }

    /** sportsMatchJob?.cancel() (parental rules). */
    fun cancelMatchJob() {
        matchGen.incrementAndGet()
        sportsMatchJob?.cancel()
    }

    /** selectSection leaving SPORTS. */
    fun stopLiveTicker() {
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = null
    }

    /** Module gating: cancel all active sports jobs without killing [scope] so it can be re-enabled live. */
    fun shutdownForModuleDisabled() {
        refreshGen.incrementAndGet()
        matchGen.incrementAndGet()
        standingsGen.incrementAndGet()
        boxScoreGen.incrementAndGet()
        sportsJob?.cancel()
        sportsJob = null
        sportsMatchJob?.cancel()
        sportsMatchJob = null
        scoreAlertDismissJob?.cancel()
        scoreAlertDismissJob = null
        scoreAlertPollJob?.cancel()
        scoreAlertPollJob = null
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = null
        standingsJob?.cancel()
        standingsJob = null
        boxScoreJob?.cancel()
        boxScoreJob = null
        onDemandEpgCacheRef.set(null)
        scoreAlertMonitor.reset()
        ui.update { cur ->
            cur.copy(
                games = emptyList(),
                sportsRefreshing = false,
                myTeams = emptyList(),
                activeScoreAlert = null,
                sports = SportsHubUiState(),
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        refreshGen.incrementAndGet()
        matchGen.incrementAndGet()
        standingsGen.incrementAndGet()
        boxScoreGen.incrementAndGet()
        sportsJob?.cancel()
        sportsJob = null
        sportsMatchJob?.cancel()
        sportsMatchJob = null
        scoreAlertDismissJob?.cancel()
        scoreAlertDismissJob = null
        scoreAlertPollJob?.cancel()
        scoreAlertPollJob = null
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = null
        standingsJob?.cancel()
        standingsJob = null
        boxScoreJob?.cancel()
        boxScoreJob = null
        scope.cancel()
    }

    /**
     * The sports half of the VM's init seeding coroutine: seeds teams, builds the DMA directory
     * and publishes leagues/regions/metros. The VM then schedules the periodic sync, refreshes
     * sports data and runs maybeSyncOnLaunch, in that order, as before.
     */
    suspend fun bootstrap() {
        val loadedBundle = store.seedTeams()
        val loadedDma = withContext(defaultDispatcher) {
            sportsConfigLoader.buildEffectiveDmaDirectory(loadedBundle)
        }
        synchronized(matcherLock) {
            sportsBundle = loadedBundle
            cachedEffectiveDmaDirectory = loadedDma
            cachedSportsMatcher = null
        }
        val leagues = loadedBundle.scoreboards.map { LeagueMeta(it.key, it.label) }
        val regions = loadedBundle.regions.map { it.region }.filter { it.isNotBlank() }.distinct()
        // Leagues are only known once the bundle loaded; only then is it safe to drop an empty enabled_leagues
        // that a bundle-less build or its backup persisted (it would otherwise disable every league).
        val repairedEmptyLeagues = leagues.isNotEmpty() && prefs.repairEmptyEnabledLeaguesOnce()
        val curEnabledLeagues = ui.value.enabledLeagues
        val effectiveLeagues = if (repairedEmptyLeagues || !prefs.hasEnabledLeagues()) {
            leagues.map { it.key }.toSet()
        } else {
            curEnabledLeagues
        }
        val defaultLeague = effectiveLeagues.firstOrNull() ?: "all"
        ui.update {
            it.copy(
                availableRegions = regions,
                availableMetros = loadedBundle.regions,
                availableLeagues = leagues,
                enabledLeagues = effectiveLeagues,
                selectedLeague = if (it.selectedLeague == "all" || it.selectedLeague in effectiveLeagues) it.selectedLeague else defaultLeague,
            )
        }
    }

    fun toggleRegionSelection(region: String) {
        if (ui.value.isMutationRestricted) return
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
        if (ui.value.isMutationRestricted) return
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
        if (ui.value.availableLeagues.isEmpty()) return
        val updated = ui.value.enabledLeagues.toMutableSet()
        if (!updated.add(leagueKey)) updated.remove(leagueKey)
        setEnabledLeagues(updated)
    }

    fun setEnabledLeagues(leagues: Set<String>) {
        if (ui.value.isMutationRestricted) return
        // With no leagues available (sports bundle not loaded) any write would persist an empty enabled_leagues
        // that later disables every league, here and on devices that import this install's backup.
        if (ui.value.availableLeagues.isEmpty()) return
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
        if (ui.value.isMutationRestricted) return
        scope.launch(ioDispatcher) {
            store.setTeamEnabled(teamKey, enabled)
        }
    }

    private fun isScoreAlertPollingEligible(): Boolean {
        val st = ui.value
        return sportsForeground && st.enabledModules.effectiveSports &&
            host.isHostForeground() &&
            st.scoreAlertsEnabled &&
            st.singlePlayer.isSinglePlayerOpen &&
            !st.effectiveParentRules.restricted &&
            st.myTeamEntities.any { it.enabled }
    }

    fun updateScoreAlertPolling() {
        if (!isScoreAlertPollingEligible()) {
            scoreAlertPollJob?.cancel()
            scoreAlertPollJob = null
            if (ui.value.effectiveParentRules.restricted) {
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
                refreshSportsData(force = false, alertOnly = ui.value.activeSection != NavSection.SPORTS)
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
        if (ui.value.isMutationRestricted) return
        prefs.putScoreAlertsEnabled(enabled)
        scoreAlertMonitor.reset()
        scoreAlertDismissJob?.cancel()
        ui.update { it.copy(scoreAlertsEnabled = enabled, activeScoreAlert = null) }
        updateScoreAlertPolling()
    }

    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        if (ui.value.isMutationRestricted) return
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
        if (!sportsForeground || !ui.value.enabledModules.effectiveSports) return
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

    fun refreshSportsData(force: Boolean = false, alertOnly: Boolean = false) {
        if (!ui.value.enabledModules.effectiveSports) return
        if (!sportsForeground && !isScoreAlertPollingEligible()) return
        sportsJob?.cancel()
        val myRefreshGen = refreshGen.incrementAndGet()
        ui.update { it.copy(sportsRefreshing = !alertOnly) }
        val job = scope.launch {
            val enabledTeamConfigs = runSuspendCatching {
                withContext(ioDispatcher) { store.getEnabledTeams() }
                    .map { sportsConfigLoader.entityToConfig(it) }
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                withContext(mainImmediate) {
                    if (refreshGen.get() == myRefreshGen && ui.value.enabledModules.effectiveSports) {
                        ui.update { it.copy(scoresStale = true) }
                    }
                }
                return@launch
            }
            val leagueKey = ui.value.selectedLeague
            val enabledLeagueSet = ui.value.enabledLeagues
            val currentBundle = synchronized(matcherLock) { sportsBundle }
            val targetSb = if (alertOnly || leagueKey == "all" || isScoreAlertPollingEligible()) {
                null
            } else {
                currentBundle.scoreboards.firstOrNull { it.key == leagueKey }
            }
            val snap = runSuspendCatching {
                espnClient.fetchMyTeamsAndLeague(
                    myTeams = enabledTeamConfigs,
                    targetScoreboard = targetSb,
                    allScoreboards = currentBundle.scoreboards,
                    forceRefresh = force,
                    enabledLeagues = enabledLeagueSet,
                    alertOnly = alertOnly,
                )
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                withContext(mainImmediate) {
                    if (refreshGen.get() == myRefreshGen && ui.value.enabledModules.effectiveSports) {
                        ui.update { it.copy(scoresStale = true) }
                    }
                }
                return@launch
            }
            ensureActive()
            if (refreshGen.get() != myRefreshGen || !ui.value.enabledModules.effectiveSports) return@launch
            if (alertOnly) {
                // P53: Evaluate score alerts directly on followed teams' games without running full matcher.
                withContext(mainImmediate) {
                    if (refreshGen.get() != myRefreshGen || !ui.value.enabledModules.effectiveSports) return@withContext
                    val curSt = ui.value
                    val enabledTeamKeys = enabledTeamConfigs.mapTo(HashSet()) { it.key }
                    if (curSt.scoreAlertsEnabled && curSt.singlePlayer.isSinglePlayerOpen && !curSt.effectiveParentRules.restricted && enabledTeamKeys.isNotEmpty()) {
                        val scoreAlert = scoreAlertMonitor.evaluate(
                            games = snap.allEvents,
                            enabled = true,
                            myTeamKeys = enabledTeamKeys,
                            spoilerSafe = curSt.scoreAlertsSpoilerSafe,
                        )
                        if (scoreAlert != null) {
                            ui.update { cur -> cur.copy(activeScoreAlert = scoreAlert) }
                            scoreAlertDismissJob?.cancel()
                            scoreAlertDismissJob = scope.launch {
                                delay(6_000L)
                                ui.update { st -> if (st.activeScoreAlert === scoreAlert) st.copy(activeScoreAlert = null) else st }
                            }
                        }
                    }
                }
                return@launch
            }
            lastEspnSnapshot = snap
            recomputeMatchedSports()
        }
        sportsJob = job
        job.invokeOnCompletion {
            ui.update { state ->
                if (refreshGen.get() == myRefreshGen) state.copy(sportsRefreshing = false) else state
            }
        }
    }

    fun recomputeMatchedSports() {
        if (!ui.value.enabledModules.effectiveSports) return
        val myGen = matchGen.incrementAndGet()
        sportsMatchJob?.cancel()
        val snap = lastEspnSnapshot ?: return
        val idx = catalogIndex
        val teamEntities = ui.value.myTeamEntities.filter { it.enabled }
        val teamConfigs = teamEntities.map { sportsConfigLoader.entityToConfig(it) }

        sportsMatchJob = scope.launch(ioDispatcher) {
            val (bundleSnap, existingDma) = synchronized(matcherLock) {
                sportsBundle to cachedEffectiveDmaDirectory
            }
            val builtDma = existingDma.ifEmpty {
                sportsConfigLoader.buildEffectiveDmaDirectory(bundleSnap)
            }
            val teamsKey = teamConfigs.hashCode()
            val matcher = synchronized(matcherLock) {
                val activeBundle = sportsBundle
                val activeDma = if (cachedEffectiveDmaDirectory.isNotEmpty()) {
                    cachedEffectiveDmaDirectory
                } else {
                    builtDma.also {
                        if (activeBundle === bundleSnap) cachedEffectiveDmaDirectory = it
                    }
                }
                cachedSportsMatcher?.takeIf { cachedSportsMatcherKey == teamsKey }
                    ?: SportsChannelMatcher(
                        myTeams = teamConfigs,
                        dmaDirectory = activeDma,
                        feedHealthStore = feedHealthStore,
                        allMetros = activeBundle.regions,
                    ).also {
                        cachedSportsMatcherKey = teamsKey
                        cachedSportsMatcher = it
                    }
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
            val teamRelevantByKey = teamConfigs.associate { mt ->
                val sched = snap.teamSchedules[mt.key].orEmpty()
                mt.key to sched.filter { g ->
                    !g.isCompleted || (nowSec - g.startTs) <= 7L * 86_400L
                }
            }
            // P01: Dynamically size match cache from current snapshot game count so >400 games never cyclically thrash.
            val totalActiveGames = filteredEvents.size + teamRelevantByKey.values.sumOf { it.size }
            val desiredMatchCap = maxOf(MAX_MATCH_CACHE_ENTRIES, (totalActiveGames * 5) / 4).coerceAtMost(4_000)
            val cachePair = sportsMatchCacheRef.get()
            val activeCache = if (cachePair != null && cachePair.first == env) {
                cachePair.second.also { it.ensureCapacity(desiredMatchCap) }
            } else {
                BoundedLruMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>(desiredMatchCap).also {
                    sportsMatchCacheRef.set(env to it)
                }
            }
            // Refresh the attachment and its EPG inputs together when the first
            // feed expires. A lower-ranked feed can still have a longer archive.
            fun cachedMatch(key: SportsMatchGameKey) =
                activeCache[key]?.takeIf { it.replayStillAvailable(nowSec) }
            fun epgBucketStartForGame(startTs: Long): Long {
                val gWinStart = startTs - 1_800L
                return (gWinStart / ON_DEMAND_EPG_BUCKET_STEP_SEC) * ON_DEMAND_EPG_BUCKET_STEP_SEC
            }
            var epgPreloadFailed = false
            val preloadedByBucketAndChannel: Map<Pair<Long, String>, List<EpgProgramEntity>> = if (idx != null && idx.queryProgramsOnDemand) {
                val uncachedGames = buildList {
                    addAll(filteredEvents)
                    teamRelevantByKey.values.forEach(::addAll)
                }.distinctBy { it.gameId }.filter { g ->
                    val gk = SportsMatchGameKey(
                        gameId = g.gameId,
                        league = g.league,
                        startTs = g.startTs,
                        isCompleted = g.isCompleted,
                        title = g.title,
                        shortTitle = g.shortTitle,
                        homeId = g.homeTeam.espnId,
                        homeName = g.homeTeam.name,
                        awayId = g.awayTeam.espnId,
                        awayName = g.awayTeam.name,
                        broadcasts = g.broadcastNetworks,
                    )
                    cachedMatch(gk) == null
                }
                val horizonStart = nowSec - ON_DEMAND_EPG_MAX_PAST_SEC
                val horizonEnd = nowSec + ON_DEMAND_EPG_MAX_FUTURE_SEC
                val epgRelevantGames = uncachedGames.filter { it.startTs in horizonStart..horizonEnd }
                if (epgRelevantGames.isEmpty()) {
                    emptyMap()
                } else {
                    val epgEnv = OnDemandEpgEnv(catalogGen = env.catalogGen, epgRev = env.epgRev)
                    val epgCachePair = onDemandEpgCacheRef.get()
                    val activeEpgCache = if (epgCachePair != null && epgCachePair.first == epgEnv) {
                        epgCachePair.second
                    } else {
                        RowBoundedEpgCache(MAX_ON_DEMAND_EPG_CACHED_ROWS).also {
                            onDemandEpgCacheRef.set(epgEnv to it)
                        }
                    }
                    // M210: Query only per-game prefiltered candidates over narrow 6h-aligned buckets (10h span) with slim projection.
                    val loaded = HashMap<Pair<Long, String>, List<EpgProgramEntity>>()
                    val missingByBucket = LinkedHashMap<Long, LinkedHashMap<String, ChannelEntity>>()
                    for (game in epgRelevantGames) {
                        ensureActive()
                        val bucketStart = epgBucketStartForGame(game.startTs)
                        val bucketEnd = bucketStart + ON_DEMAND_EPG_BUCKET_SPAN_SEC
                        val candidates = matcher.prefilterCandidateChannelsForGame(game, idx)
                        for (ch in candidates) {
                            val key = bucketStart to ch.channelId
                            if (key in loaded) continue
                            val indexed = idx.getPrograms(ch)
                            if (indexed.isNotEmpty() &&
                                indexed.minOf { it.startEpochSec } <= bucketStart &&
                                indexed.maxOf { it.endEpochSec } >= bucketEnd
                            ) {
                                loaded[key] = indexed
                                continue
                            }
                            val cached = activeEpgCache[ch.channelId to bucketStart]
                            if (cached != null) {
                                loaded[key] = cached
                                continue
                            }
                            missingByBucket.getOrPut(bucketStart) { LinkedHashMap() }[ch.channelId] = ch
                        }
                    }
                    for ((bucketStart, chMap) in missingByBucket) {
                        val bucketEnd = bucketStart + ON_DEMAND_EPG_BUCKET_SPAN_SEC
                        for (batch in chMap.values.chunked(160)) {
                            ensureActive()
                            val batchRes = runSuspendCatching {
                                host.queryChannelProgramsForSportsMatchAsync(batch, bucketStart, bucketEnd)
                            }
                            batchRes.fold(
                                onSuccess = { rowsByChannel ->
                                    for (ch in batch) {
                                        val rows = rowsByChannel[ch.channelId].orEmpty()
                                        loaded[bucketStart to ch.channelId] = rows
                                        activeEpgCache[ch.channelId to bucketStart] = rows
                                    }
                                },
                                onFailure = { err ->
                                    if (err is CancellationException) throw err
                                    epgPreloadFailed = true
                                },
                            )
                        }
                    }
                    loaded
                }
            } else {
                emptyMap()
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
                    val gWinStart = game.startTs - 1_800L
                    val gWinEnd = game.startTs + 14_400L
                    val bucketStart = epgBucketStartForGame(game.startTs)
                    val attachment = cachedMatch(gameKey) ?: matcher.matchFeeds(game, idx, nowMs) { candidates ->
                        buildMap(candidates.size) {
                            for (c in candidates) {
                                val rows = preloadedByBucketAndChannel[bucketStart to c.channelId]?.filter {
                                    it.endEpochSec > gWinStart && it.startEpochSec < gWinEnd
                                }
                                if (!rows.isNullOrEmpty()) put(c.channelId, rows)
                            }
                        }
                    }.also { computed ->
                        if (!epgPreloadFailed) {
                            activeCache[gameKey] = computed
                        }
                    }
                    attachment.applyTo(game)
                }
            }
            val enrichedGames = filteredEvents.map { g ->
                enrich(g)
            }

            val teamCards = teamConfigs.map { mt ->
                val relevant = teamRelevantByKey[mt.key].orEmpty().map { g ->
                    enrich(g)
                }
                val live = relevant.firstOrNull { it.isLive && !it.isCompleted }
                val upcoming = relevant.filter { !it.isLive && !it.isCompleted && it.startTs > nowSec }
                    .sortedBy { it.startTs }
                val next = upcoming.firstOrNull()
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
                    recentResults = relevant.filter { it.isCompleted },
                )
            }

            if (matchGen.get() != myGen || !ui.value.enabledModules.effectiveSports) return@launch
            withContext(mainImmediate) {
                if (matchGen.get() != myGen || !ui.value.enabledModules.effectiveSports) return@withContext
                val curSt = ui.value
                val enabledTeamKeys = teamConfigs.mapTo(HashSet()) { it.key }
                val scoreAlert = if (curSt.scoreAlertsEnabled && curSt.singlePlayer.isSinglePlayerOpen && !curSt.effectiveParentRules.restricted && enabledTeamKeys.isNotEmpty()) {
                    val alertCandidates = (enrichedGames + teamCards.mapNotNull { it.liveGame } + snap.allEvents).distinctBy { it.gameId }
                    scoreAlertMonitor.evaluate(
                        games = alertCandidates,
                        enabled = true,
                        myTeamKeys = enabledTeamKeys,
                        spoilerSafe = curSt.scoreAlertsSpoilerSafe,
                    )
                } else {
                    if (curSt.effectiveParentRules.restricted) {
                        // Keep the monitor baseline-free while locked (see resetScoreAlertsForRestriction).
                        scoreAlertMonitor.reset()
                        scoreAlertDismissJob?.cancel()
                    }
                    null
                }
                val keepPrevAlert = !curSt.effectiveParentRules.restricted
                var published = false
                ui.update { cur ->
                    if (!cur.enabledModules.effectiveSports || matchGen.get() != myGen) {
                        cur
                    } else {
                        published = true
                        cur.copy(
                            games = enrichedGames,
                            sports = cur.sports.invalidateFinishedGames(snap.allEvents),
                            myTeams = teamCards,
                            scoresStale = snap.scoresStale || epgPreloadFailed,
                            hasLoadedScoresOnce = true,
                            lastScoresRefreshEpochSec = snap.lastSuccessEpochSec,
                            unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(nowMs),
                            activeScoreAlert = scoreAlert ?: if (keepPrevAlert) cur.activeScoreAlert else null,
                        )
                    }
                }
                if (!published) return@withContext
                if (scoreAlert != null) {
                    scoreAlertDismissJob?.cancel()
                    scoreAlertDismissJob = scope.launch {
                        delay(6_000L)
                        ui.update { st -> if (st.activeScoreAlert === scoreAlert) st.copy(activeScoreAlert = null) else st }
                    }
                }
                host.scheduleTvHomeChannelSync()
                host.onSportsMatchesUpdated()
            }
        }
    }

    private fun resolveSportPath(sportSlug: String, leagueSlug: String): String {
        val cleanSport = sportSlug.trim().trim('/')
        val cleanLeague = leagueSlug.trim().trim('/')
        if (cleanSport.isEmpty()) {
            return sportsBundle.scoreboards.firstOrNull { it.key.equals(cleanLeague, ignoreCase = true) }?.sportPath
                ?: cleanLeague
        }
        return if ('/' in cleanSport) cleanSport else "$cleanSport/$cleanLeague"
    }

    fun loadLeagueStandings(
        sportSlug: String,
        leagueSlug: String,
        forceRefresh: Boolean = false,
    ): Job? {
        if (!ui.value.enabledModules.effectiveSports || ui.value.effectiveParentRules.restricted) {
            ui.update { cur ->
                cur.copy(sports = cur.sports.copy(isLoadingStandings = false, standingsError = null))
            }
            return null
        }
        standingsJob?.cancel()
        val myGen = standingsGen.incrementAndGet()
        val job = scope.launch {
            loadLeagueStandingsInternal(myGen, sportSlug, leagueSlug, forceRefresh)
        }
        standingsJob = job
        return job
    }

    private suspend fun loadLeagueStandingsInternal(
        myGen: Long,
        sportSlug: String,
        leagueSlug: String,
        forceRefresh: Boolean = false,
    ): LeagueStandings? {
        val st = ui.value
        if (!st.enabledModules.effectiveSports || st.effectiveParentRules.restricted) return null
        val cleanLeague = leagueSlug.trim().lowercase()
        val sportPath = resolveSportPath(sportSlug, leagueSlug)
        if (cleanLeague.isEmpty() || sportPath.isEmpty()) return null
        val leagueLabel = sportsBundle.scoreboards.firstOrNull { it.key.equals(cleanLeague, ignoreCase = true) }?.label
            ?: cleanLeague.uppercase()
        withContext(mainImmediate) {
            if (standingsGen.get() == myGen) {
                ui.update { cur ->
                    cur.copy(sports = cur.sports.copy(isLoadingStandings = true, standingsError = null))
                }
            }
        }
        return try {
            val loaded = withContext(ioDispatcher) {
                espnClient.fetchLeagueStandings(
                    leagueKey = cleanLeague,
                    leagueLabel = leagueLabel,
                    sportPath = sportPath,
                    forceRefresh = forceRefresh,
                )
            }
            if (standingsGen.get() != myGen) return null
            withContext(mainImmediate) {
                if (standingsGen.get() != myGen || !ui.value.enabledModules.effectiveSports || ui.value.effectiveParentRules.restricted) {
                    return@withContext null
                }
                ui.update { cur ->
                    if (loaded != null) {
                        cur.copy(
                            sports = cur.sports.copy(
                                standingsByLeague = putBoundedCacheEntry(
                                    cur.sports.standingsByLeague,
                                    cleanLeague,
                                    loaded,
                                    MAX_STANDINGS_CACHE_ENTRIES,
                                ),
                                activeStandings = loaded,
                                isLoadingStandings = false,
                                standingsError = null,
                            ),
                        )
                    } else {
                        cur.copy(
                            sports = cur.sports.copy(
                                isLoadingStandings = false,
                                standingsError = strings.str(VmStringKey.SPORTS_STANDINGS_UNAVAILABLE, leagueLabel),
                            ),
                        )
                    }
                }
                loaded
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val scrubbed = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(t.message.orEmpty())
                .ifBlank { strings.str(VmStringKey.SPORTS_STANDINGS_FAILED) }
            if (standingsGen.get() == myGen) {
                withContext(mainImmediate) {
                    if (standingsGen.get() == myGen) {
                        ui.update { cur ->
                            cur.copy(
                                sports = cur.sports.copy(
                                    isLoadingStandings = false,
                                    standingsError = scrubbed,
                                ),
                            )
                        }
                    }
                }
            }
            null
        } finally {
            withContext(NonCancellable + mainImmediate) {
                if (standingsGen.get() == myGen && ui.value.sports.isLoadingStandings) {
                    ui.update { cur ->
                        if (!cur.sports.isLoadingStandings) cur
                        else cur.copy(sports = cur.sports.copy(isLoadingStandings = false))
                    }
                }
            }
        }
    }

    fun loadGameBoxScore(
        sportSlug: String,
        leagueSlug: String,
        eventId: String,
        forceRefresh: Boolean = false,
    ): Job? {
        if (!ui.value.enabledModules.effectiveSports || ui.value.effectiveParentRules.restricted) {
            ui.update { cur ->
                cur.copy(sports = cur.sports.copy(isLoadingBoxScore = false, boxScoreError = null))
            }
            return null
        }
        boxScoreJob?.cancel()
        val myGen = boxScoreGen.incrementAndGet()
        val job = scope.launch {
            loadGameBoxScoreInternal(myGen, sportSlug, leagueSlug, eventId, forceRefresh)
        }
        boxScoreJob = job
        return job
    }

    private suspend fun loadGameBoxScoreInternal(
        myGen: Long,
        sportSlug: String,
        leagueSlug: String,
        eventId: String,
        forceRefresh: Boolean = false,
    ): GameBoxScore? {
        val st = ui.value
        if (!st.enabledModules.effectiveSports || st.effectiveParentRules.restricted) return null
        val cleanLeague = leagueSlug.trim().lowercase()
        val cleanEventId = eventId.trim()
        val sportPath = resolveSportPath(sportSlug, leagueSlug)
        if (cleanLeague.isEmpty() || cleanEventId.isEmpty() || sportPath.isEmpty()) return null
        val matchedGame = st.games.firstOrNull {
            it.espnEventId == cleanEventId || it.gameId == cleanEventId || it.gameId == "${cleanLeague}_$cleanEventId"
        }
        withContext(mainImmediate) {
            if (boxScoreGen.get() == myGen) {
                ui.update { cur ->
                    cur.copy(sports = cur.sports.copy(isLoadingBoxScore = true, boxScoreError = null))
                }
            }
        }
        return try {
            val loaded = withContext(ioDispatcher) {
                espnClient.fetchGameBoxScore(
                    gameId = matchedGame?.gameId ?: "${cleanLeague}_$cleanEventId",
                    espnEventId = cleanEventId,
                    leagueKey = cleanLeague,
                    sportPath = sportPath,
                    isLive = matchedGame?.isLive ?: true,
                    isCompleted = matchedGame?.isCompleted ?: false,
                    forceRefresh = forceRefresh,
                )
            }
            if (boxScoreGen.get() != myGen) return null
            withContext(mainImmediate) {
                if (boxScoreGen.get() != myGen || !ui.value.enabledModules.effectiveSports || ui.value.effectiveParentRules.restricted) {
                    return@withContext null
                }
                // A request launched during play may finish after the final score arrived.
                val current = loaded?.takeUnless { box ->
                    !box.isFinal && ui.value.games.any { it.gameId == box.gameId && it.isCompleted }
                }
                ui.update { cur ->
                    if (current != null) {
                        cur.copy(
                            sports = cur.sports.copy(
                                boxScoresByEventId = putBoundedCacheEntry(
                                    cur.sports.boxScoresByEventId,
                                    cleanEventId,
                                    current,
                                    MAX_BOX_SCORE_CACHE_ENTRIES,
                                ),
                                activeBoxScore = current,
                                isLoadingBoxScore = false,
                                boxScoreError = null,
                            ),
                        )
                    } else {
                        cur.copy(
                            sports = cur.sports.copy(
                                isLoadingBoxScore = false,
                                boxScoreError = strings.str(VmStringKey.SPORTS_BOX_SCORE_UNAVAILABLE),
                            ),
                        )
                    }
                }
                current
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val scrubbed = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(t.message.orEmpty())
                .ifBlank { strings.str(VmStringKey.SPORTS_BOX_SCORE_FAILED) }
            if (boxScoreGen.get() == myGen) {
                withContext(mainImmediate) {
                    if (boxScoreGen.get() == myGen) {
                        ui.update { cur ->
                            cur.copy(
                                sports = cur.sports.copy(
                                    isLoadingBoxScore = false,
                                    boxScoreError = scrubbed,
                                ),
                            )
                        }
                    }
                }
            }
            null
        } finally {
            withContext(NonCancellable + mainImmediate) {
                if (boxScoreGen.get() == myGen && ui.value.sports.isLoadingBoxScore) {
                    ui.update { cur ->
                        if (!cur.sports.isLoadingBoxScore) cur
                        else cur.copy(sports = cur.sports.copy(isLoadingBoxScore = false))
                    }
                }
            }
        }
    }

    private fun <K, V> putBoundedCacheEntry(
        existing: Map<K, V>,
        key: K,
        value: V,
        maxEntries: Int,
    ): Map<K, V> {
        val next = LinkedHashMap<K, V>(existing.size + 1)
        next.putAll(existing)
        next.remove(key)
        next[key] = value
        while (next.size > maxEntries) {
            val oldest = next.keys.firstOrNull() ?: break
            next.remove(oldest)
        }
        return next
    }

    private companion object {
        const val MAX_MATCH_CACHE_ENTRIES = 400
        const val MAX_ON_DEMAND_EPG_CACHED_ROWS = 25_000
        const val MAX_STANDINGS_CACHE_ENTRIES = 64
        const val MAX_BOX_SCORE_CACHE_ENTRIES = 256
        const val ON_DEMAND_EPG_BUCKET_STEP_SEC = 6L * 3_600L
        const val ON_DEMAND_EPG_BUCKET_SPAN_SEC = 11L * 3_600L
        const val ON_DEMAND_EPG_MAX_PAST_SEC = 7L * 86_400L
        const val ON_DEMAND_EPG_MAX_FUTURE_SEC = 14L * 86_400L
    }
}
