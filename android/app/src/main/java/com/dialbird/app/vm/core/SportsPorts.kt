package com.dialbird.app.vm.core

import android.content.SharedPreferences
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader

/** The "dialbird_prefs" keys written by the sports controller. */
interface SportsPrefs {
    /** prefs.contains("enabled_leagues") */
    fun hasEnabledLeagues(): Boolean
    fun putScoreAlertsEnabled(enabled: Boolean)
    fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean)
    /** One edit: selected_regions + selected_metros. */
    fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>)
    fun putEnabledLeagues(leagues: Set<String>)
}

class SharedPrefsSportsPrefs(private val prefs: SharedPreferences) : SportsPrefs {
    override fun hasEnabledLeagues(): Boolean = prefs.contains("enabled_leagues")

    override fun putScoreAlertsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("score_alerts_enabled", enabled).apply()
    }

    override fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        prefs.edit().putBoolean("score_alerts_spoiler_safe", spoilerSafe).apply()
    }

    override fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>) {
        prefs.edit()
            .putStringSet("selected_regions", regions.toHashSet())
            .putStringSet("selected_metros", metros.toHashSet())
            .apply()
    }

    override fun putEnabledLeagues(leagues: Set<String>) {
        prefs.edit().putStringSet("enabled_leagues", leagues.toHashSet()).apply()
    }
}

/** Room access for the followed-teams table, plus the bundled-config team seeding. */
interface SportsTeamStore {
    /** sportsConfigLoader.ensureTeamsSeeded(db) */
    suspend fun seedTeams(): SportsConfigBundle
    /** db.myTeamDao().getEnabled() (the caller picks the dispatcher) */
    suspend fun getEnabledTeams(): List<MyTeamEntity>
    /** db.myTeamDao().setEnabled(teamKey, enabled) (the caller picks the dispatcher) */
    suspend fun setTeamEnabled(teamKey: String, enabled: Boolean)
}

class RoomSportsTeamStore(
    private val dbProvider: () -> DialbirdDatabase,
    private val loader: SportsConfigLoader,
) : SportsTeamStore {
    override suspend fun seedTeams(): SportsConfigBundle = loader.ensureTeamsSeeded(dbProvider())
    override suspend fun getEnabledTeams(): List<MyTeamEntity> = dbProvider().myTeamDao().getEnabled()
    override suspend fun setTeamEnabled(teamKey: String, enabled: Boolean) {
        dbProvider().myTeamDao().setEnabled(teamKey, enabled)
    }
}

/** EspnClient.fetchMyTeamsAndLeague, so tests can avoid the network. */
fun interface EspnFetcher {
    suspend fun fetchMyTeamsAndLeague(
        myTeams: List<MyTeamConfig>,
        targetScoreboard: ScoreboardConfig?,
        allScoreboards: List<ScoreboardConfig>,
        forceRefresh: Boolean,
        enabledLeagues: Set<String>,
    ): EspnFetchSnapshot
}

/** Production fetcher: the EspnClient is created lazily on first fetch, as the VM's `by lazy` did. */
class LazyEspnFetcher(factory: () -> EspnClient) : EspnFetcher {
    private val espnClient by lazy(factory)

    override suspend fun fetchMyTeamsAndLeague(
        myTeams: List<MyTeamConfig>,
        targetScoreboard: ScoreboardConfig?,
        allScoreboards: List<ScoreboardConfig>,
        forceRefresh: Boolean,
        enabledLeagues: Set<String>,
    ): EspnFetchSnapshot = espnClient.fetchMyTeamsAndLeague(
        myTeams = myTeams,
        targetScoreboard = targetScoreboard,
        allScoreboards = allScoreboards,
        forceRefresh = forceRefresh,
        enabledLeagues = enabledLeagues,
    )
}
