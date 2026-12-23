package com.dialbird.app.ui.sports

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.SportsHubUiState
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.PlayerBoxScoreCategory
import com.dialbird.app.sports.PlayerBoxScoreLine
import com.dialbird.app.sports.StandingGroup
import com.dialbird.app.sports.TeamBoxScoreSection
import com.dialbird.app.sports.TeamBoxScoreStat
import com.dialbird.app.sports.TeamStandingRow
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.sports_standings_col_pts
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class SportsScreenRemediationTest {

    @Test
    fun replaysTabResetsImmediatelyWhenLockedButWaitsForInitialLoadWhenUnlocked() {
        // Locked by parental controls: reset immediately even during loading.
        assertTrue(
            shouldResetReplaysTab(
                activeSportsTab = SportsSubTab.REPLAYS,
                hasReplays = true,
                replaysLocked = true,
                hasLoadedCatalog = false,
                hasLoadedScoresOnce = false,
                isSyncing = true,
            ),
        )
        // Unlocked & still loading scores: keep REPLAYS tab until initial load finishes.
        assertFalse(
            shouldResetReplaysTab(
                activeSportsTab = SportsSubTab.REPLAYS,
                hasReplays = false,
                replaysLocked = false,
                hasLoadedCatalog = true,
                hasLoadedScoresOnce = false,
                isSyncing = false,
            ),
        )
        assertFalse(
            shouldResetReplaysTab(
                activeSportsTab = SportsSubTab.REPLAYS,
                hasReplays = false,
                replaysLocked = false,
                hasLoadedCatalog = true,
                hasLoadedScoresOnce = true,
                isSyncing = true,
            ),
        )
        // Unlocked & finished loading with zero replays: fall back cleanly.
        assertTrue(
            shouldResetReplaysTab(
                activeSportsTab = SportsSubTab.REPLAYS,
                hasReplays = false,
                replaysLocked = false,
                hasLoadedCatalog = true,
                hasLoadedScoresOnce = true,
                isSyncing = false,
            ),
        )
        // Non-replays tab: never reset.
        assertFalse(
            shouldResetReplaysTab(
                activeSportsTab = SportsSubTab.GAME_HUB,
                hasReplays = false,
                replaysLocked = true,
                hasLoadedCatalog = true,
                hasLoadedScoresOnce = true,
                isSyncing = false,
            ),
        )
    }

    @Test
    fun standingsInfoCardsAreTvFocusable() = runComposeUiTest {
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    Box(Modifier.size(600.dp, 400.dp)) {
                        FocusableSportsInfoCard(modifier = Modifier.testTag("division_card")) {
                            Text("AFC East")
                        }
                    }
                }
            }
        }
        onNodeWithTag("division_card").assert(isFocusable())
    }

    @Test
    fun pointsStandingsHeaderFollowsTheAppLanguage() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        // The rows below are supplied directly, so the store must not fetch standings.
        store.setEnabledAppModules(EnabledAppModules(iptvLive = true, sportsHub = false))
        runComposeUiTest {
            Locale.setDefault(Locale.FRENCH)
            val pointsLabel = runBlocking { getString(Res.string.sports_standings_col_pts) }
            assertNotEquals("PTS", pointsLabel)
            val standings = LeagueStandings(
                leagueKey = "epl",
                leagueLabel = "Premier League",
                groups = listOf(
                    StandingGroup(
                        name = "Table",
                        entries = listOf(TeamStandingRow(teamId = "t1", teamName = "Arsenal", wins = "20", losses = "4", points = "66")),
                    ),
                ),
            )
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.FRENCH) {
                    CompositionLocalProvider(LocalIsTvDevice provides false) {
                        Box(Modifier.size(900.dp, 700.dp)) {
                            LeagueStandingsTab(
                                state = MainUiState(sports = SportsHubUiState(standingsByLeague = mapOf("epl" to standings))),
                                standingsLeagues = listOf(LeagueMeta(key = "epl", label = "Premier League")),
                                selectedLeagueKey = "epl",
                                onSelectLeague = {},
                                viewModel = store,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("66", useUnmergedTree = true).assertExists()
            onNodeWithText(pointsLabel, useUnmergedTree = true).assertExists()
            assertTrue(onAllNodesWithText("PTS", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun boxScoreDialogMakesSectionsTvFocusableAndShowsAllAthletesPastTwelve() = runComposeUiTest {
        val athletes = (1..16).map { n ->
            PlayerBoxScoreLine(
                playerId = "p$n",
                displayName = "Athlete $n",
                jersey = n.toString(),
                position = "G",
                stats = listOf("PTS" to "${n * 2}"),
            )
        }
        val boxScore = GameBoxScore(
            gameId = "nba_101",
            espnEventId = "101",
            leagueKey = "nba",
            statusDetail = "Final",
            awayTeam = TeamBoxScoreSection(
                teamId = "t1",
                teamName = "Celtics",
                abbreviation = "BOS",
                score = "112",
                linescores = listOf("28", "30", "26", "28"),
                teamStats = listOf(TeamBoxScoreStat("fg", "FG%", "51.2%")),
                playerCategories = listOf(
                    PlayerBoxScoreCategory(name = "Scoring", athletes = athletes),
                ),
            ),
            homeTeam = TeamBoxScoreSection(
                teamId = "t2",
                teamName = "Lakers",
                abbreviation = "LAL",
                score = "105",
                linescores = listOf("24", "27", "28", "26"),
            ),
            leadersSummary = listOf("BOS: Athlete 16 (32 PTS)"),
        )
        val game = GameEventItem(
            gameId = "nba_101",
            espnEventId = "101",
            league = "nba",
            title = "Celtics at Lakers",
            isCompleted = true,
        )
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    BoxScoreDialog(
                        game = game,
                        sportsState = SportsHubUiState(
                            boxScoresByEventId = mapOf("101" to boxScore),
                            activeBoxScore = boxScore,
                        ),
                        onRefresh = {},
                        onDismiss = {},
                    )
                }
            }
        }
        waitForIdle()
        for (line in listOf("BOS: Athlete 16 (32 PTS)", "51.2%", "#16 Athlete 16 (G)")) {
            val text = hasText(line, substring = true)
            onNode(hasScrollAction()).performScrollToNode(text)
            onNode(isFocusable() and hasAnyDescendant(text), useUnmergedTree = true).assertExists()
        }
    }
}
