package com.dialbird.app.vm.core

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader

/** The preference keys written by the sports controller. */
interface SportsPrefs {
    fun hasEnabledLeagues(): Boolean
    fun putScoreAlertsEnabled(enabled: Boolean)
    fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean)
    /** Atomic write of selected_regions + selected_metros. */
    fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>)
    fun putEnabledLeagues(leagues: Set<String>)
}

/** Room access for the followed-teams table plus bundled-config team seeding. */
interface SportsTeamStore {
    suspend fun seedTeams(): SportsConfigBundle
    suspend fun getEnabledTeams(): List<MyTeamEntity>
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

/** EspnClient.fetchMyTeamsAndLeague seam so tests avoid network I/O. */
fun interface EspnFetcher {
    suspend fun fetchMyTeamsAndLeague(
        myTeams: List<MyTeamConfig>,
        targetScoreboard: ScoreboardConfig?,
        allScoreboards: List<ScoreboardConfig>,
        forceRefresh: Boolean,
        enabledLeagues: Set<String>,
    ): EspnFetchSnapshot

    suspend fun fetchLeagueStandings(
        leagueKey: String,
        leagueLabel: String,
        sportPath: String,
        forceRefresh: Boolean,
    ): LeagueStandings? = null

    suspend fun fetchGameBoxScore(
        gameId: String,
        espnEventId: String,
        leagueKey: String,
        sportPath: String,
        isLive: Boolean,
        isCompleted: Boolean,
        forceRefresh: Boolean,
    ): GameBoxScore? = null
}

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

    override suspend fun fetchLeagueStandings(
        leagueKey: String,
        leagueLabel: String,
        sportPath: String,
        forceRefresh: Boolean,
    ): LeagueStandings? = espnClient.fetchLeagueStandings(
        leagueKey = leagueKey,
        leagueLabel = leagueLabel,
        sportPath = sportPath,
        forceRefresh = forceRefresh,
    )

    override suspend fun fetchGameBoxScore(
        gameId: String,
        espnEventId: String,
        leagueKey: String,
        sportPath: String,
        isLive: Boolean,
        isCompleted: Boolean,
        forceRefresh: Boolean,
    ): GameBoxScore? = espnClient.fetchGameBoxScore(
        gameId = gameId,
        espnEventId = espnEventId,
        leagueKey = leagueKey,
        sportPath = sportPath,
        isLive = isLive,
        isCompleted = isCompleted,
        forceRefresh = forceRefresh,
    )
}
