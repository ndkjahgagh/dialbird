package com.dialbird.app.sports

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

data class LiveScoreAlert(
    val gameId: String,
    val leagueLabel: String,
    val headline: String,
    val detail: String,
    val isSpoilerSafe: Boolean = false,
    val timestampMs: Long = Clock.System.now().toEpochMilliseconds(),
)

/**
 * Play-Safe, opt-in score change detector for followed live sports events.
 */
class ScoreAlertMonitor(
    private val cooldownMs: Long = 15_000L,
    private val staleAfterMs: Long = 5 * 60_000L,
    private val disappearGraceMs: Long = DEFAULT_DISAPPEAR_GRACE_MS,
) {
    private val lock = SynchronizedObject()
    private var seeded = false
    private val lastScoresByGameId = HashMap<String, Pair<String, String>>()
    private val pendingSinceMsByGameId = HashMap<String, Long>()
    private val lastSeenLiveAtMsByGameId = HashMap<String, Long>()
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
        lastSeenLiveAtMsByGameId.clear()
        lastEvaluatedAtMs = 0L
    }

    private fun isCoolingDown(nowMs: Long): Boolean {
        if (lastAlertAtMs <= 0L) return false
        val elapsed = nowMs - lastAlertAtMs
        if (elapsed < 0L) return false
        return elapsed < cooldownMs
    }

    fun evaluate(
        games: List<GameEventItem>,
        enabled: Boolean,
        myTeamKeys: Set<String> = emptySet(),
        spoilerSafe: Boolean = false,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): LiveScoreAlert? {
        synchronized(lock) {
            if (!enabled || myTeamKeys.isEmpty()) {
                clearBaselinesLocked()
                return null
            }
            val followedGames = games
                .filter { g -> g.myTeamKeys.any { it in myTeamKeys } }
                .distinctBy { it.gameId }
            val liveGames = followedGames.filter { it.isLive && !it.isCompleted }

            if (seeded && lastEvaluatedAtMs > 0L && (nowMs - lastEvaluatedAtMs) > staleAfterMs) {
                clearBaselinesLocked()
            }
            lastEvaluatedAtMs = nowMs

            if (!seeded) {
                for (g in liveGames) {
                    lastScoresByGameId[g.gameId] = scorePair(g) ?: continue
                    lastSeenLiveAtMsByGameId[g.gameId] = nowMs
                }
                pendingSinceMsByGameId.clear()
                seeded = true
                return null
            }

            val liveIds = HashSet<String>(liveGames.size)
            for (g in liveGames) {
                liveIds.add(g.gameId)
                lastSeenLiveAtMsByGameId[g.gameId] = nowMs
            }

            val newlyCompletedTracked = followedGames.filter { g ->
                g.isCompleted && g.gameId in lastScoresByGameId
            }
            val newlyCompletedIds = newlyCompletedTracked.mapTo(HashSet(newlyCompletedTracked.size)) { it.gameId }

            // Evict disappeared baselines only after disappearGraceMs so transient poll blips don't drop alerts.
            val expiredIds = ArrayList<String>()
            for (gid in lastScoresByGameId.keys) {
                if (gid in liveIds || gid in newlyCompletedIds) continue
                val lastSeen = lastSeenLiveAtMsByGameId[gid] ?: 0L
                val absentMs = if (nowMs >= lastSeen) nowMs - lastSeen else 0L
                if (absentMs >= disappearGraceMs) {
                    expiredIds.add(gid)
                }
            }
            for (gid in expiredIds) {
                lastScoresByGameId.remove(gid)
                pendingSinceMsByGameId.remove(gid)
                lastSeenLiveAtMsByGameId.remove(gid)
            }

            val evaluable = ArrayList<GameEventItem>(liveGames.size + newlyCompletedTracked.size)
            evaluable.addAll(liveGames)
            evaluable.addAll(newlyCompletedTracked)

            val pending = ArrayList<IndexedValue<GameEventItem>>()
            for ((index, g) in evaluable.withIndex()) {
                val curPair = scorePair(g) ?: continue
                val prevPair = lastScoresByGameId[g.gameId]
                if (prevPair == null) {
                    if (!g.isCompleted) {
                        lastScoresByGameId[g.gameId] = curPair
                        lastSeenLiveAtMsByGameId[g.gameId] = nowMs
                    }
                    pendingSinceMsByGameId.remove(g.gameId)
                } else if (prevPair == curPair) {
                    pendingSinceMsByGameId.remove(g.gameId)
                    if (g.isCompleted) {
                        lastScoresByGameId.remove(g.gameId)
                        lastSeenLiveAtMsByGameId.remove(g.gameId)
                    }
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
            if (winner.isCompleted) {
                lastScoresByGameId.remove(winner.gameId)
                lastSeenLiveAtMsByGameId.remove(winner.gameId)
            } else {
                lastScoresByGameId[winner.gameId] = checkNotNull(scorePair(winner))
            }
            pendingSinceMsByGameId.remove(winner.gameId)
            lastAlertAtMs = nowMs

            return buildAlert(winner, spoilerSafe, nowMs)
        }
    }

    private fun scorePair(g: GameEventItem): Pair<String, String>? {
        val away = g.awayTeam.score.trim()
        val home = g.homeTeam.score.trim()
        return if (away.isEmpty() || home.isEmpty()) null else away to home
    }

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
            val (aScore, hScore) = checkNotNull(scorePair(winner))
            "$awayAbbr $aScore - $hScore $homeAbbr"
        }
        // Both status fields are provider text and can include the winner and final score.
        val detail = if (spoilerSafe) "Live update" else winner.statusDetail.trim().ifBlank { winner.statusName }
        return LiveScoreAlert(
            gameId = winner.gameId,
            leagueLabel = winner.leagueLabel.ifBlank { winner.league.uppercase() },
            headline = headline,
            detail = detail,
            isSpoilerSafe = spoilerSafe,
            timestampMs = nowMs,
        )
    }

    companion object {
        const val DEFAULT_DISAPPEAR_GRACE_MS = 150_000L
    }
}
