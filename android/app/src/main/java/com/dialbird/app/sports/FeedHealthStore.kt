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
        records.compute(channelId) { _, existing ->
            val rec = existing ?: HealthRecord()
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
            rec
        }
    }

    fun clearChannel(channelId: String) {
        records.remove(channelId)
    }

    fun reconcileCatalogTitles(channelsById: Map<String, ChannelEntity>) {
        for (cid in records.keys.toList()) {
            val ch = channelsById[cid]
            records.computeIfPresent(cid) { _, rec ->
                if (ch == null) {
                    null
                } else {
                    synchronized(rec) {
                        if (rec.titleSnapshot.isNotEmpty() && ch.title != rec.titleSnapshot) null else rec
                    }
                }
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

    fun healthSnapshot(nowMs: Long = System.currentTimeMillis()): Map<String, Pair<Int, Int>> {
        if (records.isEmpty()) return emptyMap()
        val out = HashMap<String, Pair<Int, Int>>()
        for (cid in records.keys.toList()) {
            var entry: Pair<Int, Int>? = null
            records.computeIfPresent(cid) { _, rec ->
                synchronized(rec) {
                    while (rec.recentFailuresMs.isNotEmpty() && (nowMs - rec.recentFailuresMs.first()) > 600_000L) {
                        rec.recentFailuresMs.removeFirst()
                    }
                    val recent = rec.recentFailuresMs.size
                    val tier = when {
                        nowMs < rec.deadCooldownUntilMs -> 2
                        nowMs < rec.softPenaltyUntilMs -> 1
                        else -> 0
                    }
                    if (tier > 0 || recent > 0) {
                        entry = tier to recent
                        rec
                    } else {
                        null
                    }
                }
            }
            entry?.let { out[cid] = it }
        }
        return out
    }

    fun unhealthyChannelIds(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val out = HashSet<String>()
        for (cid in records.keys.toList()) {
            var isUnhealthy = false
            records.computeIfPresent(cid) { _, rec ->
                synchronized(rec) {
                    while (rec.recentFailuresMs.isNotEmpty() && (nowMs - rec.recentFailuresMs.first()) > 600_000L) {
                        rec.recentFailuresMs.removeFirst()
                    }
                    val unhealthy = nowMs < rec.deadCooldownUntilMs || nowMs < rec.softPenaltyUntilMs
                    isUnhealthy = unhealthy
                    if (!unhealthy && rec.recentFailuresMs.isEmpty()) null else rec
                }
            }
            if (isUnhealthy) {
                out.add(cid)
            }
        }
        return out
    }
}
