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
 *
 * State rules:
 * - A game's baseline score is only advanced when the game is first seen, when its score did not
 *   change, or when an alert for it is actually surfaced. A change suppressed by the cooldown (or
 *   by another game winning the same poll) stays pending and alerts on a later poll with the
 *   game's latest score (coalesced), as long as the game is still live and followed.
 * - When several games are pending, the one that has been pending longest wins; ties are broken by
 *   the order of [games] passed to [evaluate].
 * - While disabled (or with no followed teams) all baselines are dropped, so re-enabling re-seeds
 *   silently instead of alerting on changes that happened while alerts were off. The same silent
 *   re-seed happens when [evaluate] has not been called for [staleAfterMs] (e.g. polling paused).
 * - Games that are no longer live/followed are forgotten, so state never grows unbounded.
 */
class ScoreAlertMonitor(
    private val cooldownMs: Long = 15_000L,
    private val staleAfterMs: Long = 5 * 60_000L,
) {
    private val lock = Any()
    private var seeded = false
    private val lastScoresByGameId = HashMap<String, Pair<String, String>>()
    private val pendingSinceMsByGameId = HashMap<String, Long>()
    private var lastAlertAtMs = 0L
    private var lastEvaluatedAtMs = 0L

    fun reset() {
        synchronized(lock) {
            clearBaselinesLocked()
            lastAlertAtMs = 0L
        }
    }

    private fun clearBaselinesLocked() {
        seeded = false
        lastScoresByGameId.clear()
        pendingSinceMsByGameId.clear()
        lastEvaluatedAtMs = 0L
    }

    private fun isCoolingDown(nowMs: Long): Boolean {
        if (lastAlertAtMs <= 0L) return false
        val elapsed = nowMs - lastAlertAtMs
        // A clock that moved backwards must not suppress alerts until it catches up again.
        if (elapsed < 0L) return false
        return elapsed < cooldownMs
    }

    fun evaluate(
        games: List<GameEventItem>,
        enabled: Boolean,
        myTeamKeys: Set<String> = emptySet(),
        spoilerSafe: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): LiveScoreAlert? {
        synchronized(lock) {
            if (!enabled || myTeamKeys.isEmpty()) {
                // Drop baselines so re-enabling never compares against stale scores.
                clearBaselinesLocked()
                return null
            }
            val liveGames = games
                .filter { g -> g.isLive && !g.isCompleted && g.myTeamKeys.any { it in myTeamKeys } }
                .distinctBy { it.gameId }

            if (seeded && lastEvaluatedAtMs > 0L && (nowMs - lastEvaluatedAtMs) > staleAfterMs) {
                clearBaselinesLocked()
            }
            lastEvaluatedAtMs = nowMs

            val activeIds = HashSet<String>(liveGames.size)
            for (g in liveGames) activeIds.add(g.gameId)
            lastScoresByGameId.keys.retainAll(activeIds)
            pendingSinceMsByGameId.keys.retainAll(activeIds)

            if (!seeded) {
                for (g in liveGames) {
                    lastScoresByGameId[g.gameId] = scorePair(g)
                }
                pendingSinceMsByGameId.clear()
                seeded = true
                return null
            }

            // Classify every game: new -> silent baseline; unchanged -> not pending; changed -> pending.
            val pending = ArrayList<IndexedValue<GameEventItem>>()
            for ((index, g) in liveGames.withIndex()) {
                val curPair = scorePair(g)
                val prevPair = lastScoresByGameId[g.gameId]
                if (prevPair == null) {
                    lastScoresByGameId[g.gameId] = curPair
                    pendingSinceMsByGameId.remove(g.gameId)
                } else if (prevPair == curPair) {
                    pendingSinceMsByGameId.remove(g.gameId)
                } else {
                    if (g.gameId !in pendingSinceMsByGameId) pendingSinceMsByGameId[g.gameId] = nowMs
                    pending.add(IndexedValue(index, g))
                }
            }
            if (pending.isEmpty()) return null
            if (isCoolingDown(nowMs)) return null

            val winner = pending.minWithOrNull(
                compareBy<IndexedValue<GameEventItem>>(
                    { pendingSinceMsByGameId[it.value.gameId] ?: nowMs },
                    { it.index },
                ),
            )!!.value
            lastScoresByGameId[winner.gameId] = scorePair(winner)
            pendingSinceMsByGameId.remove(winner.gameId)
            lastAlertAtMs = nowMs

            return buildAlert(winner, spoilerSafe, nowMs)
        }
    }

    private fun scorePair(g: GameEventItem): Pair<String, String> =
        g.awayTeam.score.trim().ifBlank { "0" } to g.homeTeam.score.trim().ifBlank { "0" }

    private fun buildAlert(winner: GameEventItem, spoilerSafe: Boolean, nowMs: Long): LiveScoreAlert {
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
