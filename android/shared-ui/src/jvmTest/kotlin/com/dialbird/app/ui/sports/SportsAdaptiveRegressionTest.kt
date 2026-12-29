package com.dialbird.app.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.withTestDialbirdStore
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SportsAdaptiveRegressionTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val nowSec = 1_760_011_200L
    private val game = GameEventItem(
        gameId = "basketball", title = "Washington at Philadelphia", shortTitle = "WAS at PHI",
        startTs = nowSec, isLive = true, league = "nba", statusName = "STATUS_IN_PROGRESS",
        statusDetail = "99:59", broadcastNetworks = listOf("Network One"),
        awayTeam = TeamCompetitor(name = "Washington", abbreviation = "WAS", score = "127"),
        homeTeam = TeamCompetitor(name = "Philadelphia", abbreviation = "PHI", score = "118"),
    )
    private val progress = PlaybackProgressEntity(
        itemKey = "catchup:final", itemType = "catchup", itemId = "final", title = "Championship final",
        positionMs = 6_100_000L, durationMs = 10_000_000L, updatedAtEpochMs = nowSec * 1000L,
    )

    private fun SemanticsNodeInteraction.assertLegible() {
        val results = mutableListOf<TextLayoutResult>()
        assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(results))
        }
        val layout = results.single()
        val text = layout.layoutInput.text.text
        val bounds = fetchSemanticsNode().boundsInRoot
        val details = "$text size=${layout.size} visible=$bounds paragraph=${layout.multiParagraph.width}" +
            "×${layout.multiParagraph.height} lines=${layout.lineCount} overflow=${layout.hasVisualOverflow}"
        // Skiko allocates the available paragraph width even for a short
        // intrinsic-width Text. Verify the painted lines and viewport separately.
        if (layout.hasVisualOverflow) {
            assertTrue(details, layout.multiParagraph.width > layout.size.width)
        }
        assertFalse(details, layout.didOverflowHeight)
        assertEquals(details, text.length, layout.getLineEnd(layout.lineCount - 1))
        assertEquals(details, layout.size.width.toFloat(), bounds.width, 1f)
        assertEquals(details, layout.size.height.toFloat(), bounds.height, 1f)
        for (i in 0 until layout.lineCount) {
            assertFalse(details, layout.isLineEllipsized(i))
            val span = layout.getLineRight(i) - layout.getLineLeft(i)
            assertTrue("$details span=$span", span <= layout.size.width + 0.5f)
            assertTrue(details, layout.getLineBottom(i) <= layout.size.height + 0.5f)
        }
    }

    @Test
    fun threeDigitScoresKeepTheirSidesAsTvBadgesCollapseAndReturn() = runComposeUiTest {
        var width by mutableStateOf(620)
        var scale by mutableStateOf(1f)
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides true,
                        LocalLayoutDirection provides LayoutDirection.Rtl,
                        LocalDensity provides Density(1f, scale),
                    ) {
                        Box(Modifier.size(width.dp, 550.dp)) { GameScorecard(game.copy(broadcastNetworks = listOf("Regional Athletics Network")), onClick = {}) }
                    }
                }
            }
        }
        val away = onNodeWithText("WAS", useUnmergedTree = true)
        val home = onNodeWithText("PHI", useUnmergedTree = true)
        val pair = onNodeWithText("127 – 118", substring = true, useUnmergedTree = true)
        for (font in listOf(1f, 1.3f, 1.5f, 2f)) {
            runOnIdle { scale = font }
            away.assertLegible()
            home.assertLegible()
            pair.assertLegible()
            val score = pair.fetchSemanticsNode().boundsInRoot
            assertTrue(away.fetchSemanticsNode().boundsInRoot.right <= score.left)
            assertTrue(score.right <= home.fetchSemanticsNode().boundsInRoot.left)
        }
        runOnIdle { width = 284 }
        away.assertDoesNotExist()
        home.assertDoesNotExist()
        pair.assertDoesNotExist()
        onNodeWithText("99:59", substring = true, useUnmergedTree = true).assertLegible()
        val a = onNodeWithText("127", useUnmergedTree = true)
        val b = onNodeWithText("118", useUnmergedTree = true)
        a.assertLegible()
        b.assertLegible()
        assertTrue(a.fetchSemanticsNode().boundsInRoot.bottom <= b.fetchSemanticsNode().boundsInRoot.top)
        runOnIdle { width = 620 }
        pair.assertLegible()
    }

    @Test
    fun mergedReplayCardFitsAfterNarrowingAndTextGrowth() =
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            runComposeUiTest {
                var width by mutableStateOf(600)
                var scale by mutableStateOf(1f)
                var published by mutableStateOf(false)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f, scale),
                            LocalLayoutDirection provides LayoutDirection.Rtl,
                        ) {
                            Box(Modifier.size(width.dp, 640.dp)) {
                                GameReplaysTab(
                                    catchup = emptyList(),
                                    state = MainUiState(continueWatching = if (published) listOf(progress) else emptyList()),
                                    viewModel = store,
                                    eventsReady = published,
                                )
                            }
                        }
                    }
                }
                mainClock.advanceTimeBy(500L)
                onNodeWithText("No replays available").assertDoesNotExist()
                runOnIdle { published = true }
                val card = hasClickAction() and hasText(progress.title)
                waitUntil(timeoutMillis = 5_000) { onAllNodes(card).fetchSemanticsNodes().isNotEmpty() }
                for ((viewport, font) in listOf(600 to 1f, 360 to 1.3f, 320 to 1.5f, 280 to 2f, 600 to 2f)) {
                    runOnIdle {
                        width = viewport
                        scale = font
                    }
                    val node = onNode(card).assertIsDisplayed().fetchSemanticsNode()
                    assertTrue("Card width ${node.size.width} at $viewport dp", node.size.width <= viewport)
                    assertEquals(node.size.width.toFloat(), node.boundsInRoot.width, 1f)
                    onNodeWithText(progress.title, useUnmergedTree = true).assertLegible()
                    onNodeWithText(" / ", substring = true, useUnmergedTree = true).assertLegible()
                }
            }
        }

    @Test
    fun spotlightAndTeamCardReflowAtDoubleTextWithoutLosingTheTeam() =
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            runComposeUiTest {
                val team = MyTeamCard(
                    key = "club", displayName = "Borussia Dortmund", shortName = "BVB", badgeCode = "BVB",
                    liveGame = game, upcoming14d = listOf(game),
                )
                val state = MainUiState(myTeams = listOf(team), hasLoadedScoresOnce = true)
                var width by mutableStateOf(640)
                var scale by mutableStateOf(1f)
                val clock = mutableStateOf(nowSec)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides (width > 360),
                            LocalLayoutDirection provides LayoutDirection.Rtl,
                            LocalDensity provides Density(1f, scale),
                            LocalMinuteClockEpoch provides nowSec * 1000L,
                        ) {
                            Box(Modifier.size(width.dp, 680.dp)) {
                                MyTeamsTab(
                                    state.copy(isTvDevice = width > 360), store, utc, width <= 360,
                                    scheduleClock = clock,
                                )
                            }
                        }
                    }
                }
                val score = onNodeWithText("WAS 127 – 118 PHI", substring = true, useUnmergedTree = true)
                score.assertLegible()
                runOnIdle { scale = 2f }
                score.assertLegible()
                runOnIdle { width = 320 }
                score.assertLegible()
                val target = hasText(team.displayName) and hasClickAction()
                val outer = hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction())
                // A horizontal row can be composed while only its top pixels
                // intersect the vertical viewport. Bring the whole section in.
                onNode(outer).performScrollToKey("all_teams_row")
                val card = onNode(target).performScrollTo().assertIsDisplayed()
                onNodeWithText(team.displayName, useUnmergedTree = true).assertLegible()
                val bounds = card.fetchSemanticsNode()
                // The clickable semantics start inside the outer focus ring.
                val ring = with(Density(1f, scale)) { CinemaTokens.CardRingPadding.roundToPx() }
                assertEquals(320, bounds.size.width + 2 * ring)
                assertEquals(ring.toFloat(), bounds.boundsInRoot.left, 1f)
                assertEquals(320f - ring, bounds.boundsInRoot.right, 1f)
                assertEquals(bounds.size.height.toFloat(), bounds.boundsInRoot.height, 1f)
                runOnIdle { clock.value += 60L }
                card.assertIsDisplayed().performClick()
                val network = hasAnyAncestor(isDialog()) and hasText("Network One")
                onNode(network, useUnmergedTree = true).assertLegible()
                val status = hasAnyAncestor(isDialog()) and hasText("99:59", substring = true)
                val first = onNode(status, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val second = onNode(network, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertFalse("Stacked team schedule tags overlap", first.overlaps(second))
            }
        }

    @Test
    fun unevenTvGridMovesDownToTheSameColumnAndKeepsBoxScoreSeparate() =
        withTestDialbirdStore(channels = emptyList(), isTvDevice = true) { store, _ ->
            runComposeUiTest {
                val first = game.copy(gameId = "one", title = "First fixture")
                val second = game.copy(
                    gameId = "two", title = "No box score", league = "",
                    broadcastNetworks = emptyList(),
                )
                val third = game.copy(gameId = "three", title = "Next fixture")
                val state = MainUiState(isTvDevice = true, games = listOf(first, second, third))
                val opened = mutableListOf<String>()
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalLayoutDirection provides LayoutDirection.Rtl,
                            LocalDensity provides Density(1f, 1.3f),
                        ) {
                            Box(Modifier.size(700.dp, 750.dp)) {
                                GameHubTab(
                                    emptyList(), state, store, utc, false,
                                    onOpenBoxScore = { opened.add(it.gameId) },
                                )
                            }
                        }
                    }
                }
                val firstButton = hasContentDescription("Box Score, First fixture")
                val nextButton = hasContentDescription("Box Score, Next fixture")
                onNodeWithContentDescription("Box Score, No box score").assertDoesNotExist()
                val top = onNode(firstButton).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val bottom = onNode(nextButton).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals(top.left, bottom.left, 1f)
                assertTrue(top.bottom < bottom.top)
                onNode(firstButton).requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
                waitForIdle()
                val focus = onNode(isFocused()).assertIsDisplayed()
                val focused = focus.fetchSemanticsNode()
                focus.assert(nextButton or hasAnyDescendant(nextButton)) {
                    "Down from $top should reach $bottom, got ${focused.boundsInRoot} ${focused.config}"
                }
                onNode(nextButton).requestFocus().performKeyInput { pressKey(Key.Enter) }
                runOnIdle { assertEquals(listOf("three"), opened) }
            }
        }

    @Test
    fun rtlTabFadeTracksTheHiddenEdgeAndReservesRefreshSpace() =
        withTestDialbirdStore(channels = emptyList(), isTvDevice = true) { store, _ ->
            runComposeUiTest {
                val state = MainUiState(
                    isTvDevice = true, activeSportsTab = SportsSubTab.MY_TEAMS,
                    continueWatching = listOf(progress), hasLoadedScoresOnce = true,
                )
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalDensity provides Density(1f, 1.5f),
                            LocalLayoutDirection provides LayoutDirection.Rtl,
                        ) {
                            Box(Modifier.size(330.dp, 520.dp).background(Color.Magenta)) {
                                SportsScreen(state, store, utc)
                            }
                        }
                    }
                }
                val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
                val strip = onNode(hasScrollAction() and hasAnyDescendant(tab))
                val viewport = strip.fetchSemanticsNode().boundsInRoot
                val refresh = onNodeWithText("Refresh").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(viewport.left - refresh.right >= 9f)
                fun assertFade(onLeft: Boolean) {
                    val image = strip.captureToImage().toPixelMap()
                    val left = image[1, 1].red
                    val right = image[image.width - 2, 1].red
                    assertTrue("Wrong hidden edge at $left and $right", if (onLeft) left + 0.3f < right else right + 0.3f < left)
                }
                assertFade(onLeft = true)
                val tabs = onAllNodes(tab)
                val last = tabs[tabs.fetchSemanticsNodes().lastIndex]
                last.performScrollTo().requestFocus().assertIsFocused().assertIsDisplayed()
                waitForIdle()
                assertFade(onLeft = false)
                assertEquals(viewport, strip.fetchSemanticsNode().boundsInRoot)
                assertEquals(refresh, onNodeWithText("Refresh").fetchSemanticsNode().boundsInRoot)
            }
        }
}
