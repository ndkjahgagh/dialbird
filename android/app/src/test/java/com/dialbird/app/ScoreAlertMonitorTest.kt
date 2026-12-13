package com.dialbird.app

import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.TeamCompetitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ScoreAlertMonitorTest {

    private val teams = setOf("kc", "buf")

    private fun game(
        id: String,
        team: String,
        away: String,
        home: String,
        isLive: Boolean = true,
        isCompleted: Boolean = false,
    ) = GameEventItem(
        gameId = id,
        league = "nfl",
        leagueLabel = "NFL",
        isLive = isLive,
        isCompleted = isCompleted,
        statusDetail = "Q2",
        myTeamKeys = listOf(team),
        awayTeam = TeamCompetitor(abbreviation = "A$id", score = away),
        homeTeam = TeamCompetitor(abbreviation = "H$id", score = home),
    )

    private fun ScoreAlertMonitor.eval(nowMs: Long, vararg games: GameEventItem, enabled: Boolean = true) =
        evaluate(games.toList(), enabled = enabled, myTeamKeys = teams, nowMs = nowMs)

    @Test
    fun firstEvaluation_seedsSilently() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        assertNull(m.eval(1_000L, game("g1", "kc", "7", "0")))
        assertNull(m.eval(2_000L, game("g1", "kc", "7", "0")))
        assertEquals("g1", m.eval(3_000L, game("g1", "kc", "14", "0"))?.gameId)
    }

    @Test
    fun changeForOtherGameDuringCooldown_isNotLost() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        val a = m.eval(10_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "0", "0"))
        assertEquals("g1", a?.gameId)
        // g2 scores inside g1's cooldown -> suppressed but must stay pending.
        assertNull(m.eval(15_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        assertNull(m.eval(20_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        // Cooldown expired: g2 alert surfaces even though its score has not changed again.
        val b = m.eval(25_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0"))
        assertEquals("g2", b?.gameId)
        assertEquals("Ag2 3 - 0 Hg2", b!!.headline)
        // And only once.
        assertNull(m.eval(60_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
    }

    @Test
    fun suppressedChange_isCoalescedWithLaterChange() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"))
        assertNotNull(m.eval(2_000L, game("g1", "kc", "7", "0")))
        assertNull(m.eval(5_000L, game("g1", "kc", "7", "3")))
        val alert = m.eval(20_000L, game("g1", "kc", "14", "3"))
        assertEquals("Ag1 14 - 3 Hg1", alert?.headline)
        assertNull(m.eval(40_000L, game("g1", "kc", "14", "3")))
    }

    @Test
    fun pendingChangeRevertedToBaseline_doesNotAlert() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        assertNotNull(m.eval(2_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "0", "0")))
        assertNull(m.eval(3_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        // Score correction back to the baseline before the cooldown expires.
        assertNull(m.eval(30_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "0", "0")))
    }

    @Test
    fun simultaneousChanges_alertOneAndKeepOthersPendingInInputOrder() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        val first = m.eval(2_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0"))
        assertEquals("g1", first?.gameId)
        assertNull(m.eval(10_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        val second = m.eval(17_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0"))
        assertEquals("g2", second?.gameId)
        assertNull(m.eval(40_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
    }

    @Test
    fun longestPendingGame_winsOverNewerChange() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        assertEquals("g1", m.eval(2_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "0", "0"))?.gameId)
        // g2 changes during cooldown (pending since 5s), then g1 changes again (pending since 10s).
        assertNull(m.eval(5_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        assertNull(m.eval(10_000L, game("g1", "kc", "14", "0"), game("g2", "buf", "3", "0")))
        assertEquals("g2", m.eval(20_000L, game("g1", "kc", "14", "0"), game("g2", "buf", "3", "0"))?.gameId)
        assertEquals("g1", m.eval(40_000L, game("g1", "kc", "14", "0"), game("g2", "buf", "3", "0"))?.gameId)
    }

    @Test
    fun disabled_dropsBaselines_soReEnableDoesNotFireStaleAlerts() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"))
        assertNull(m.eval(30_000L, game("g1", "kc", "7", "0"), enabled = false))
        // Re-enabled: re-seeds silently against the current score.
        assertNull(m.eval(40_000L, game("g1", "kc", "7", "0")))
        assertNull(m.eval(80_000L, game("g1", "kc", "7", "0")))
        assertEquals("g1", m.eval(90_000L, game("g1", "kc", "14", "0"))?.gameId)
    }

    @Test
    fun disabled_dropsPendingChanges() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        assertNotNull(m.eval(2_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        assertNull(m.eval(5_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0"), enabled = false))
        assertNull(m.eval(30_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        assertNull(m.eval(60_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
    }

    @Test
    fun emptyFollowedTeams_actsLikeDisabled() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"))
        assertNull(m.evaluate(listOf(game("g1", "kc", "7", "0")), enabled = true, myTeamKeys = emptySet(), nowMs = 2_000L))
        assertNull(m.eval(3_000L, game("g1", "kc", "7", "0")))
    }

    @Test
    fun longGapBetweenEvaluations_reSeedsSilently() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L, staleAfterMs = 60_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"))
        assertNull(m.eval(200_000L, game("g1", "kc", "21", "0")))
        assertEquals("g1", m.eval(230_000L, game("g1", "kc", "28", "0"))?.gameId)
    }

    @Test
    fun pendingGameThatEndsFiresWalkOffAlertAndDisappearedGameUsesGraceWindow() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L, disappearGraceMs = 150_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g2", "buf", "0", "0"))
        assertNotNull(m.eval(2_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "0", "0")))
        assertNull(m.eval(3_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        // g2 finishes with the changed score after cooldown expires: walk-off / final-score alert fires (P1-38).
        val walkOff = m.eval(
            30_000L,
            game("g1", "kc", "7", "0"),
            game("g2", "buf", "3", "0", isLive = false, isCompleted = true),
        )
        assertEquals("g2", walkOff?.gameId)
        assertEquals("Ag2 3 - 0 Hg2", walkOff?.headline)
        // Once completed and alerted, g2's baseline is cleared; reappearing as live re-seeds silently.
        assertNull(m.eval(60_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "3", "0")))
        // Transient disappearance shorter than disappearGraceMs (150s) preserves baseline (poll blip resilience).
        assertNull(m.eval(90_000L, game("g1", "kc", "7", "0")))
        val afterBlip = m.eval(120_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "10", "0"))
        assertEquals("g2", afterBlip?.gameId)
        // Disappearing longer than disappearGraceMs (150s) evicts the baseline cleanly.
        assertNull(m.eval(280_000L, game("g1", "kc", "7", "0")))
        assertNull(m.eval(300_000L, game("g1", "kc", "7", "0"), game("g2", "buf", "17", "0")))
    }

    @Test
    fun clockMovingBackwards_doesNotSuppressAlertsIndefinitely() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000_000L, game("g1", "kc", "0", "0"))
        assertNotNull(m.eval(1_010_000L, game("g1", "kc", "7", "0")))
        assertEquals("g1", m.eval(500_000L, game("g1", "kc", "14", "0"))?.gameId)
    }

    @Test
    fun duplicateGameIds_useFirstOccurrence() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"), game("g1", "kc", "99", "99"))
        assertNull(m.eval(2_000L, game("g1", "kc", "0", "0"), game("g1", "kc", "99", "99")))
    }

    @Test
    fun reset_clearsCooldownAndBaselines() {
        val m = ScoreAlertMonitor(cooldownMs = 15_000L)
        m.eval(1_000L, game("g1", "kc", "0", "0"))
        assertNotNull(m.eval(2_000L, game("g1", "kc", "7", "0")))
        m.reset()
        assertNull(m.eval(3_000L, game("g1", "kc", "14", "0")))
        assertEquals("g1", m.eval(4_000L, game("g1", "kc", "21", "0"))?.gameId)
    }
}
