package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import java.util.concurrent.ConcurrentHashMap

class FeedHealthStore {
    private data class HealthRecord(
        var softPenaltyUntilMs: Long = 0L,
        var deadCooldownUntilMs: Long = 0L,
        val recentFailuresMs: ArrayDeque<Long> = ArrayDeque(),
        var titleSnapshot: String = "",
    )

    private val records = ConcurrentHashMap<String, HealthRecord>()

    fun recordFailure(
        channelId: String,
        titleSnapshot: String = "",
        hardDead: Boolean = false,
        penaltySec: Long = 900L,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val rec = records.getOrPut(channelId) { HealthRecord() }
        synchronized(rec) {
            while (rec.recentFailuresMs.isNotEmpty() && (nowMs - rec.recentFailuresMs.first()) > 600_000L) {
                rec.recentFailuresMs.removeFirst()
            }
            rec.recentFailuresMs.addLast(nowMs)
            val durMs = maxOf(60_000L, penaltySec * 1000L)
            rec.softPenaltyUntilMs = maxOf(rec.softPenaltyUntilMs, nowMs + durMs)
            if (titleSnapshot.isNotEmpty()) rec.titleSnapshot = titleSnapshot
            if (hardDead || rec.recentFailuresMs.size >= 3) {
                rec.deadCooldownUntilMs = maxOf(rec.deadCooldownUntilMs, nowMs + maxOf(300_000L, durMs))
            }
        }
    }

    fun clearChannel(channelId: String) {
        records.remove(channelId)
    }

    fun reconcileCatalogTitles(channelsById: Map<String, ChannelEntity>) {
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val (cid, rec) = it.next()
            val ch = channelsById[cid]
            val shouldRemove = if (ch == null) {
                true
            } else {
                synchronized(rec) {
                    rec.titleSnapshot.isNotEmpty() && ch.title != rec.titleSnapshot
                }
            }
            if (shouldRemove) {
                it.remove()
            }
        }
    }

    fun healthTier(channelId: String, nowMs: Long = System.currentTimeMillis()): Pair<Int, Int> {
        val rec = records[channelId] ?: return 0 to 0
        synchronized(rec) {
            val recent = rec.recentFailuresMs.count { (nowMs - it) <= 600_000L }
            return when {
                nowMs < rec.deadCooldownUntilMs -> 2 to recent
                nowMs < rec.softPenaltyUntilMs -> 1 to recent
                else -> 0 to recent
            }
        }
    }

    fun unhealthyChannelIds(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val out = HashSet<String>()
        for ((cid, _) in records) {
            if (healthTier(cid, nowMs).first > 0) out.add(cid)
        }
        return out
    }
}
