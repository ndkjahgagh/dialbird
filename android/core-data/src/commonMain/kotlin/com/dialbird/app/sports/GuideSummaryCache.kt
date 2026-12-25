package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity

object GuideSummaryCache {
    const val SEARCH_HORIZON = 18 * 3600L

    private val PROGRAM_START_ORDER = compareBy<EpgProgramEntity>({ it.startEpochSec }, { it.id })

    private class TvgWinner(
        var priority: Int,
        var sourceId: String,
        var programs: ArrayList<EpgProgramEntity>,
    )

    private class IndexedPrograms(
        val bySourceAndTvg: HashMap<String, HashMap<String, ArrayList<EpgProgramEntity>>>,
        val byTvg: HashMap<String, TvgWinner>,
    )

    private class SourceWinner(
        var priority: Int,
        var sourceId: String,
    )

    private fun indexPrograms(
        programs: List<EpgProgramEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
    ): IndexedPrograms {
        val bySourceAndTvg = HashMap<String, HashMap<String, ArrayList<EpgProgramEntity>>>()
        val byTvg = HashMap<String, TvgWinner>()
        for (i in programs.indices) {
            val p = programs[i]
            val src = sourcesById[p.sourceId]
            if (src != null && !src.enabled) continue
            val srcMap = bySourceAndTvg.getOrPut(p.sourceId) { HashMap() }
            val srcList = srcMap.getOrPut(p.tvgIdLower) { ArrayList(4) }
            srcList.add(p)
            val prio = src?.priority ?: 100_000
            val existingWinner = byTvg[p.tvgIdLower]
            if (existingWinner == null) {
                byTvg[p.tvgIdLower] = TvgWinner(prio, p.sourceId, srcList)
            } else if (prio < existingWinner.priority ||
                (prio == existingWinner.priority && p.sourceId < existingWinner.sourceId)
            ) {
                existingWinner.priority = prio
                existingWinner.sourceId = p.sourceId
                existingWinner.programs = srcList
            }
        }
        return IndexedPrograms(bySourceAndTvg, byTvg)
    }

    private fun effectiveTvgForChannel(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        effectiveGuideIds: Map<String, String>,
    ): String = pref?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ?: effectiveGuideIds[ch.channelId]?.takeIf { it.isNotEmpty() }
        ?: ch.tvgIdLower

    /**
     * Single authoritative EPG program resolver shared by live guide queries, startup cache generation,
     * and PeriodicSyncWorker. Filters disabled playlist sources, selects one winning fallback source
     * per tvgIdLower by lowest priority (matching Room SQL `COALESCE(s.priority, 100000) ASC`), and
     * applies each program's supplying source offset plus the channel override.
     * Always returns each channel's programs ordered by `(startEpochSec ASC, id ASC)`.
     */
    fun resolveProgramsByChannel(
        channels: List<ChannelEntity>,
        programs: List<EpgProgramEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        windowStartSec: Long? = null,
        windowEndSec: Long? = null,
        effectiveGuideIds: Map<String, String> = emptyMap(),
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty() || programs.isEmpty()) return emptyMap()
        val indexed = indexPrograms(programs, sourcesById)
        val out = LinkedHashMap<String, List<EpgProgramEntity>>(channels.size)
        for (ch in channels) {
            val pref = channelPrefs[ch.channelId]
            val effTvg = effectiveTvgForChannel(ch, pref, effectiveGuideIds)
            if (effTvg.isEmpty()) continue
            val rawProgs = indexed.bySourceAndTvg[ch.sourceId]?.get(effTvg)
                ?: indexed.byTvg[effTvg]?.programs
                ?: continue
            if (rawProgs.isEmpty()) continue
            // All programs in rawProgs belong to one supplying source; compute offset once per channel.
            val srcOffMin = sourcesById[rawProgs[0].sourceId]?.epgOffsetMinutes ?: 0
            // Playlist tvg-shift is a per-channel guide display offset stacked on the user override.
            val totalOffMin = srcOffMin + (pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes
            val shifted = ArrayList<EpgProgramEntity>(rawProgs.size)
            var isSorted = true
            var prevStart = Long.MIN_VALUE
            var prevId = Long.MIN_VALUE
            for (i in rawProgs.indices) {
                val p = rawProgs[i]
                val eff = if (totalOffMin == 0) p else p.withDisplayOffset(totalOffMin)
                if (windowStartSec != null && windowEndSec != null) {
                    if (eff.endEpochSec <= windowStartSec || eff.startEpochSec >= windowEndSec) continue
                }
                if (eff.startEpochSec < prevStart || (eff.startEpochSec == prevStart && eff.id < prevId)) {
                    isSorted = false
                }
                prevStart = eff.startEpochSec
                prevId = eff.id
                shifted.add(eff)
            }
            if (shifted.isNotEmpty()) {
                if (!isSorted && shifted.size > 1) {
                    shifted.sortWith(PROGRAM_START_ORDER)
                }
                out[ch.channelId] = shifted
            }
        }
        return out
    }

    /**
     * Order-independent, zero-`Pair` summary builder (`C2` + `C6`).
     * Selects the exact same `(current, next)` pair as [EpgSelectionPolicy.selectCurrentAndNext]
     * without requiring pre-sorted SQL input and without allocating full shifted program lists per channel.
     */
    fun buildSummaryMap(
        channels: List<ChannelEntity>,
        programs: List<EpgProgramEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        nowEpochSec: Long,
        effectiveGuideIds: Map<String, String> = emptyMap(),
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty() || programs.isEmpty()) return emptyMap()
        val indexed = indexPrograms(programs, sourcesById)
        val windowEndSec = nowEpochSec + SEARCH_HORIZON
        val out = LinkedHashMap<String, List<EpgProgramEntity>>(channels.size)
        for (ch in channels) {
            val pref = channelPrefs[ch.channelId]
            val effTvg = effectiveTvgForChannel(ch, pref, effectiveGuideIds)
            if (effTvg.isEmpty()) continue
            val rawProgs = indexed.bySourceAndTvg[ch.sourceId]?.get(effTvg)
                ?: indexed.byTvg[effTvg]?.programs
                ?: continue
            if (rawProgs.isEmpty()) continue

            val srcOffMin = sourcesById[rawProgs[0].sourceId]?.epgOffsetMinutes ?: 0
            val totalOffMin = srcOffMin + (pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes
            val totalOffSec = totalOffMin * 60L

            // Pass 1: Locate earliest active current program (effStart <= now < effEnd) and earliest upcoming program.
            var current: EpgProgramEntity? = null
            var currentStart = Long.MAX_VALUE
            var currentEnd = Long.MIN_VALUE
            var currentId = Long.MAX_VALUE
            var earliestUpcoming: EpgProgramEntity? = null
            var upcomingStart = Long.MAX_VALUE
            var upcomingId = Long.MAX_VALUE

            for (i in rawProgs.indices) {
                val p = rawProgs[i]
                val effStart = if (totalOffMin == 0) p.startEpochSec else p.providerStartEpochSec() + totalOffSec
                val effEnd = if (totalOffMin == 0) p.endEpochSec else p.providerEndEpochSec() + totalOffSec
                if (effEnd <= nowEpochSec || effStart >= windowEndSec) continue
                if (effStart <= nowEpochSec) {
                    if (current == null || effStart < currentStart || (effStart == currentStart && p.id < currentId)) {
                        current = p
                        currentStart = effStart
                        currentEnd = effEnd
                        currentId = p.id
                    }
                } else if (current == null) {
                    if (earliestUpcoming == null || effStart < upcomingStart || (effStart == upcomingStart && p.id < upcomingId)) {
                        earliestUpcoming = p
                        upcomingStart = effStart
                        upcomingId = p.id
                    }
                }
            }

            if (current == null) {
                if (earliestUpcoming != null) {
                    val effNext = if (totalOffMin == 0) earliestUpcoming else earliestUpcoming.withDisplayOffset(totalOffMin)
                    out[ch.channelId] = listOf(effNext.strippedForSummary())
                }
                continue
            }

            // Pass 2: Match EpgSelectionPolicy.selectCurrentAndNext next-program priority (non-overlapping first, else later start).
            var nextAfter: EpgProgramEntity? = null
            var nextAfterStart = Long.MAX_VALUE
            var nextAfterId = Long.MAX_VALUE
            var nextOverlap: EpgProgramEntity? = null
            var nextOverlapStart = Long.MAX_VALUE
            var nextOverlapId = Long.MAX_VALUE

            for (i in rawProgs.indices) {
                val p = rawProgs[i]
                if (p === current) continue
                val effStart = if (totalOffMin == 0) p.startEpochSec else p.providerStartEpochSec() + totalOffSec
                val effEnd = if (totalOffMin == 0) p.endEpochSec else p.providerEndEpochSec() + totalOffSec
                if (effEnd <= nowEpochSec || effStart >= windowEndSec) continue
                if (effStart >= currentEnd) {
                    if (nextAfter == null || effStart < nextAfterStart || (effStart == nextAfterStart && p.id < nextAfterId)) {
                        nextAfter = p
                        nextAfterStart = effStart
                        nextAfterId = p.id
                    }
                } else if (nextAfter == null && effStart > currentStart) {
                    if (nextOverlap == null || effStart < nextOverlapStart || (effStart == nextOverlapStart && p.id < nextOverlapId)) {
                        nextOverlap = p
                        nextOverlapStart = effStart
                        nextOverlapId = p.id
                    }
                }
            }

            val effCur = (if (totalOffMin == 0) current else current.withDisplayOffset(totalOffMin)).strippedForSummary()
            val chosenNext = nextAfter ?: nextOverlap
            out[ch.channelId] = if (chosenNext != null) {
                val effNext = (if (totalOffMin == 0) chosenNext else chosenNext.withDisplayOffset(totalOffMin)).strippedForSummary()
                listOf(effCur, effNext)
            } else {
                listOf(effCur)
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
        effectiveGuideIds: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        if (channels.isEmpty() || availableTvgSources.isEmpty()) return emptyMap()
        val tvgsBySource = HashMap<String, HashSet<String>>()
        val fallbackWinner = HashMap<String, SourceWinner>()
        for (i in availableTvgSources.indices) {
            val pair = availableTvgSources[i]
            val src = sourcesById[pair.sourceId]
            if (src != null && !src.enabled) continue
            tvgsBySource.getOrPut(pair.sourceId) { HashSet() }.add(pair.tvgIdLower)
            val prio = src?.priority ?: 100_000
            val cur = fallbackWinner[pair.tvgIdLower]
            if (cur == null) {
                fallbackWinner[pair.tvgIdLower] = SourceWinner(prio, pair.sourceId)
            } else if (prio < cur.priority || (prio == cur.priority && pair.sourceId < cur.sourceId)) {
                cur.priority = prio
                cur.sourceId = pair.sourceId
            }
        }
        val out = HashMap<String, String>(channels.size)
        for (ch in channels) {
            val effTvg = effectiveTvgForChannel(ch, channelPrefs[ch.channelId], effectiveGuideIds)
            if (effTvg.isEmpty()) continue
            val winner = if (tvgsBySource[ch.sourceId]?.contains(effTvg) == true) {
                ch.sourceId
            } else {
                fallbackWinner[effTvg]?.sourceId
            }
            if (winner != null) out[ch.channelId] = winner
        }
        return out
    }
}
