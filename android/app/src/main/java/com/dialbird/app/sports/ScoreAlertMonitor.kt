package com.dialbird.app.sports

data class LiveScoreAlert(
    val gameId: String,
    val leagueLabel: String,
    val headline: String,
    val detail: String,
    val isSpoilerSafe: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Play-Safe, opt-in score change detector for followed live sports events.
 * Suppresses initial seed deltas so opening the player never triggers a flood, and enforces a
 * configurable cooldown (default 15s) between surfaced overlay alerts.
 */
class ScoreAlertMonitor(
    private val cooldownMs: Long = 15_000L,
) {
    private val lock = Any()
    private var seeded = false
    private val lastScoresByGameId = HashMap<String, Pair<String, String>>()
    private var lastAlertAtMs = 0L

    fun reset() {
        synchronized(lock) {
            seeded = false
            lastScoresByGameId.clear()
            lastAlertAtMs = 0L
        }
    }

    fun evaluate(
        games: List<GameEventItem>,
        enabled: Boolean,
        myTeamKeys: Set<String> = emptySet(),
        spoilerSafe: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): LiveScoreAlert? {
        if (!enabled || myTeamKeys.isEmpty()) return null
        val liveGames = games.filter { g ->
            g.isLive && g.myTeamKeys.any { it in myTeamKeys }
        }
        synchronized(lock) {
            val activeIds = HashSet<String>(liveGames.size)
            for (g in liveGames) activeIds.add(g.gameId)
            lastScoresByGameId.keys.retainAll(activeIds)

            fun scorePair(g: GameEventItem): Pair<String, String> =
                g.awayTeam.score.trim().ifBlank { "0" } to g.homeTeam.score.trim().ifBlank { "0" }

            if (!seeded) {
                for (g in liveGames) {
                    lastScoresByGameId[g.gameId] = scorePair(g)
                }
                seeded = true
                return null
            }

            var triggered: GameEventItem? = null
            for (g in liveGames) {
                val curPair = scorePair(g)
                val prevPair = lastScoresByGameId[g.gameId]
                if (prevPair == null || prevPair == curPair) {
                    lastScoresByGameId[g.gameId] = curPair
                } else if (triggered == null) {
                    triggered = g
                    lastScoresByGameId[g.gameId] = curPair
                }
            }
            val winner = triggered ?: return null
            if (lastAlertAtMs > 0L && (nowMs - lastAlertAtMs) < cooldownMs) return null
            lastAlertAtMs = nowMs

            val awayAbbr = winner.awayTeam.abbreviation.ifBlank {
                winner.awayTeam.shortName.ifBlank { winner.awayTeam.name }
            }.take(10)
            val homeAbbr = winner.homeTeam.abbreviation.ifBlank {
                winner.homeTeam.shortName.ifBlank { winner.homeTeam.name }
            }.take(10)
            val headline = if (spoilerSafe) {
                "$awayAbbr vs $homeAbbr"
            } else {
                val aScore = winner.awayTeam.score.trim().ifBlank { "0" }
                val hScore = winner.homeTeam.score.trim().ifBlank { "0" }
                "$awayAbbr $aScore - $hScore $homeAbbr"
            }
            val detail = winner.statusDetail.trim().ifBlank { if (spoilerSafe) "Live update" else winner.statusName }
            return LiveScoreAlert(
                gameId = winner.gameId,
                leagueLabel = winner.leagueLabel.ifBlank { winner.league.uppercase() },
                headline = headline,
                detail = detail,
                isSpoilerSafe = spoilerSafe,
                timestampMs = nowMs,
            )
        }
    }
}
