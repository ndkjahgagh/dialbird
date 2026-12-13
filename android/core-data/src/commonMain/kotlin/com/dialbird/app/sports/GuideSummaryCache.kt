package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Keeps only the current and next programme for each channel between bounded Room reads. */
class GuideSummaryCache(private val channels: List<ChannelEntity>) {
    private val lock = SynchronizedObject()
    private val initialCap = ((channels.size * 4) / 3 + 1).coerceAtLeast(16)
    private val refreshTimes = HashMap<String, Long>(initialCap)
    private val summaries = HashMap<String, List<EpgProgramEntity>>(initialCap)
    private var nextRefresh = Long.MIN_VALUE
    private var lastClock = Long.MIN_VALUE
    private var emittedOnce = false

    fun refresh(
        now: Long,
        load: (List<ChannelEntity>, Long, Long) -> Map<String, List<EpgProgramEntity>>,
    ): Map<String, List<EpgProgramEntity>>? = synchronized(lock) {
        val clockMovedBack = now < lastClock
        if (!clockMovedBack && now < nextRefresh) {
            lastClock = now
            return@synchronized null
        }

        val due = channels.filter { clockMovedBack || (refreshTimes[it.channelId] ?: Long.MIN_VALUE) <= now }
        val stagedSummaries = HashMap<String, List<EpgProgramEntity>?>(due.size)
        val stagedRefreshTimes = HashMap<String, Long>(due.size)
        for (batch in due.chunked(96)) {
            val rows = load(batch, now, now + SEARCH_HORIZON)
            for (channel in batch) {
                val (current, next) = EpgSelectionPolicy.selectCurrentAndNext(rows[channel.channelId].orEmpty(), now)
                if (current == null && next == null) {
                    stagedSummaries[channel.channelId] = null
                } else {
                    stagedSummaries[channel.channelId] = listOfNotNull(
                        current?.let(::stripForSummary),
                        next?.let(::stripForSummary),
                    )
                }
                // During a gap, refill when the first future programme starts. For an empty
                // guide, periodically check for rows entering the rolling search horizon.
                val boundary = current?.endEpochSec ?: next?.startEpochSec ?: Long.MAX_VALUE
                stagedRefreshTimes[channel.channelId] = if (next == null) minOf(now + 3600L, boundary) else boundary
            }
        }

        // Commit staged batch results atomically only after every load() batch succeeded.
        var changed = !emittedOnce
        for ((channelId, nextList) in stagedSummaries) {
            if (nextList == null) {
                if (summaries.remove(channelId) != null) changed = true
            } else {
                if (summaries.put(channelId, nextList) != nextList) changed = true
            }
        }
        refreshTimes.putAll(stagedRefreshTimes)
        lastClock = now
        nextRefresh = refreshTimes.values.minOrNull() ?: Long.MAX_VALUE
        emittedOnce = true
        if (changed) summaries.toMap() else null
    }

    fun delayMillis(now: Long): Long = synchronized(lock) {
        val target = nextRefresh
        if (target <= now) return@synchronized 1_000L
        if (now <= 0L && target > Long.MAX_VALUE + now) return@synchronized 60_000L
        (target - now).coerceIn(1L, 60L) * 1000L
    }

    companion object {
        const val SEARCH_HORIZON = 18 * 3600L

        /**
         * Single authoritative EPG program resolver shared by live guide queries, startup cache generation,
         * and PeriodicSyncWorker. Filters disabled playlist sources, selects one winning fallback source
         * per tvgIdLower by lowest priority (matching Room SQL `COALESCE(s.priority, 100000) ASC`), and
         * applies each program's supplying source offset plus the channel override.
         */
        private fun stripForSummary(p: EpgProgramEntity): EpgProgramEntity =
            if (p.description.isEmpty() && p.normBlob.isEmpty()) p else p.copy(description = "", normBlob = "")

        fun resolveProgramsByChannel(
            channels: List<ChannelEntity>,
            programs: List<EpgProgramEntity>,
            channelPrefs: Map<String, ChannelPrefEntity>,
            sourcesById: Map<String, PlaylistSourceEntity>,
            windowStartSec: Long? = null,
            windowEndSec: Long? = null,
        ): Map<String, List<EpgProgramEntity>> {
            if (channels.isEmpty() || programs.isEmpty()) return emptyMap()
            val bySourceAndTvg = HashMap<Pair<String, String>, MutableList<EpgProgramEntity>>()
            val byTvg = HashMap<String, MutableList<EpgProgramEntity>>()
            val byTvgWinner = HashMap<String, Pair<Int, String>>() // tvg -> (priority, sourceId)
            for (p in programs) {
                val src = sourcesById[p.sourceId]
                if (src != null && !src.enabled) continue
                bySourceAndTvg.getOrPut(p.sourceId to p.tvgIdLower) { ArrayList() }.add(p)
                val prio = src?.priority ?: 100_000
                val existingWinner = byTvgWinner[p.tvgIdLower]
                when {
                    existingWinner == null ||
                        prio < existingWinner.first ||
                        (prio == existingWinner.first && p.sourceId < existingWinner.second) -> {
                        byTvgWinner[p.tvgIdLower] = prio to p.sourceId
                        byTvg[p.tvgIdLower] = ArrayList<EpgProgramEntity>().apply { add(p) }
                    }
                    existingWinner.second == p.sourceId -> {
                        byTvg[p.tvgIdLower]?.add(p)
                    }
                }
            }
            val out = LinkedHashMap<String, List<EpgProgramEntity>>(channels.size)
            for (ch in channels) {
                val pref = channelPrefs[ch.channelId]
                val effTvg = pref?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    ?: ch.tvgIdLower
                if (effTvg.isEmpty()) continue
                val rawProgs = bySourceAndTvg[ch.sourceId to effTvg] ?: byTvg[effTvg] ?: continue
                // Playlist tvg-shift is a per-channel guide display offset stacked on the user override.
                val chOffMin = (pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes
                val shifted = ArrayList<EpgProgramEntity>(rawProgs.size)
                for (p in rawProgs) {
                    val srcOffMin = sourcesById[p.sourceId]?.epgOffsetMinutes ?: 0
                    val totalOffMin = srcOffMin + chOffMin
                    val eff = if (totalOffMin == 0) p else p.withDisplayOffset(totalOffMin)
                    if (windowStartSec != null && windowEndSec != null) {
                        if (eff.endEpochSec <= windowStartSec || eff.startEpochSec >= windowEndSec) continue
                    }
                    shifted.add(eff)
                }
                if (shifted.isNotEmpty()) {
                    out[ch.channelId] = shifted
                }
            }
            return out
        }

        fun buildSummaryMap(
            channels: List<ChannelEntity>,
            programs: List<EpgProgramEntity>,
            channelPrefs: Map<String, ChannelPrefEntity>,
            sourcesById: Map<String, PlaylistSourceEntity>,
            nowEpochSec: Long,
        ): Map<String, List<EpgProgramEntity>> {
            val resolved = resolveProgramsByChannel(
                channels = channels,
                programs = programs,
                channelPrefs = channelPrefs,
                sourcesById = sourcesById,
                windowStartSec = nowEpochSec,
                windowEndSec = nowEpochSec + SEARCH_HORIZON,
            )
            if (resolved.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, List<EpgProgramEntity>>(resolved.size)
            for ((chId, progs) in resolved) {
                val (current, next) = EpgSelectionPolicy.selectCurrentAndNext(progs, nowEpochSec)
                if (current != null || next != null) {
                    out[chId] = listOfNotNull(current?.let(::stripForSummary), next?.let(::stripForSummary))
                }
            }
            return out
        }

        /**
         * Computes the single authoritative supplying `sourceId` for each channel using the exact
         * same deterministic winner rule as [resolveProgramsByChannel] (owning source first, else
         * enabled supplying source with lowest `(priority ASC, sourceId ASC)`).
         */
        fun resolveWinningSourceByChannel(
            channels: List<ChannelEntity>,
            availableTvgSources: List<com.dialbird.app.data.db.TvgSourcePair>,
            channelPrefs: Map<String, ChannelPrefEntity>,
            sourcesById: Map<String, PlaylistSourceEntity>,
        ): Map<String, String> {
            if (channels.isEmpty() || availableTvgSources.isEmpty()) return emptyMap()
            val hasSourceAndTvg = HashSet<Pair<String, String>>(availableTvgSources.size)
            val fallbackWinner = HashMap<String, Pair<Int, String>>()
            for (pair in availableTvgSources) {
                val src = sourcesById[pair.sourceId]
                if (src != null && !src.enabled) continue
                hasSourceAndTvg.add(pair.sourceId to pair.tvgIdLower)
                val prio = src?.priority ?: 100_000
                val cur = fallbackWinner[pair.tvgIdLower]
                if (cur == null || prio < cur.first || (prio == cur.first && pair.sourceId < cur.second)) {
                    fallbackWinner[pair.tvgIdLower] = prio to pair.sourceId
                }
            }
            val out = HashMap<String, String>(channels.size)
            for (ch in channels) {
                val effTvg = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase()
                    ?.takeIf { it.isNotEmpty() } ?: ch.tvgIdLower
                if (effTvg.isEmpty()) continue
                val winner = if ((ch.sourceId to effTvg) in hasSourceAndTvg) {
                    ch.sourceId
                } else {
                    fallbackWinner[effTvg]?.second
                }
                if (winner != null) out[ch.channelId] = winner
            }
            return out
        }

        fun resolveWinningSourceByChannelFromPrograms(
            channels: List<ChannelEntity>,
            programs: List<EpgProgramEntity>,
            channelPrefs: Map<String, ChannelPrefEntity>,
            sourcesById: Map<String, PlaylistSourceEntity>,
        ): Map<String, String> {
            if (channels.isEmpty() || programs.isEmpty()) return emptyMap()
            val seen = HashSet<Pair<String, String>>()
            val pairs = ArrayList<com.dialbird.app.data.db.TvgSourcePair>()
            for (p in programs) {
                if (seen.add(p.tvgIdLower to p.sourceId)) {
                    pairs.add(com.dialbird.app.data.db.TvgSourcePair(p.tvgIdLower, p.sourceId))
                }
            }
            return resolveWinningSourceByChannel(channels, pairs, channelPrefs, sourcesById)
        }
    }
}
