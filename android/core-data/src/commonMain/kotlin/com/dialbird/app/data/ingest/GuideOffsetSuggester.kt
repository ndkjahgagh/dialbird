package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ProgramOffsetSampleRow
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A9: Detects when a provider's guide timestamps are consistently shifted relative to other providers.
 * Suggestions are advisory only and never auto-applied or allowed to overwrite a user's typed offset.
 */
object GuideOffsetSuggester {
    const val MIN_COMPARABLE_IDS = 50
    const val MIN_AGREEMENT_RATIO = 0.80
    private const val MAX_SHIFT_MINUTES = 12 * 60
    private const val BUCKET_MINUTES = 30

    /**
     * Returns `sourceId -> suggestedEpgOffsetMinutes` (the correction to ADD to that source's timestamps).
     * Requires at least [MIN_COMPARABLE_IDS] shared guide IDs, >= 80% agreement on one non-zero shift,
     * and at least two other sources that agree with each other (shift 0).
     */
    fun suggestOffsets(samples: List<ProgramOffsetSampleRow>): Map<String, Int> {
        if (samples.isEmpty()) return emptyMap()
        // sourceId -> (tvgIdLower -> (normalizedTitle -> first startEpochSec))
        val bySource = HashMap<String, HashMap<String, HashMap<String, Long>>>()
        for (row in samples) {
            val normTitle = SmartChannelMapper.normalizeProviderText(row.title).lowercase().trim()
            if (normTitle.length < 3 || row.tvgIdLower.isBlank()) continue
            val srcMap = bySource.getOrPut(row.sourceId) { HashMap() }
            val tvgMap = srcMap.getOrPut(row.tvgIdLower) { HashMap() }
            if (normTitle !in tvgMap) tvgMap[normTitle] = row.startEpochSec
        }
        val sourceIds = bySource.keys.sorted()
        if (sourceIds.size < 3) return emptyMap()

        // Pairwise modal shift in minutes: (srcA, srcB) -> (modalShiftMinutes, agreementCount, totalIds)
        data class PairShift(val modalMinutes: Int, val agreed: Int, val total: Int) {
            val isStrong: Boolean get() = total >= MIN_COMPARABLE_IDS && agreed.toDouble() / total.toDouble() >= MIN_AGREEMENT_RATIO
        }

        fun comparePair(aId: String, bId: String): PairShift? {
            val aMap = bySource[aId] ?: return null
            val bMap = bySource[bId] ?: return null
            val smaller = if (aMap.size <= bMap.size) aMap else bMap
            val perIdShift = ArrayList<Int>()
            for (tvgId in smaller.keys) {
                val pa = aMap[tvgId] ?: continue
                val pb = bMap[tvgId] ?: continue
                val localCounts = HashMap<Int, Int>()
                for ((title, startA) in pa) {
                    val startB = pb[title] ?: continue
                    val diffMin = ((startA - startB) / 60.0)
                    if (abs(diffMin) > MAX_SHIFT_MINUTES) continue
                    val rounded = (diffMin / BUCKET_MINUTES).roundToInt() * BUCKET_MINUTES
                    localCounts[rounded] = (localCounts[rounded] ?: 0) + 1
                }
                val top = localCounts.entries.maxByOrNull { it.value } ?: continue
                if (top.value >= 1) perIdShift.add(top.key)
            }
            if (perIdShift.isEmpty()) return null
            val modeCounts = HashMap<Int, Int>()
            for (s in perIdShift) modeCounts[s] = (modeCounts[s] ?: 0) + 1
            val modal = modeCounts.entries.maxByOrNull { it.value } ?: return null
            return PairShift(modal.key, modal.value, perIdShift.size)
        }

        val suggestions = LinkedHashMap<String, Int>()
        val pairCache = HashMap<Pair<String, String>, PairShift?>()
        fun cachedCompare(a: String, b: String): PairShift? {
            pairCache[a to b]?.let { return it }
            val r = comparePair(a, b)
            pairCache[a to b] = r
            pairCache[b to a] = r?.copy(modalMinutes = -r.modalMinutes)
            return r
        }

        for (target in sourceIds) {
            val others = sourceIds.filter { it != target }
            val nonZeroByShift = HashMap<Int, MutableList<String>>()
            for (other in others) {
                val res = cachedCompare(target, other) ?: continue
                if (res.isStrong && res.modalMinutes != 0) {
                    nonZeroByShift.getOrPut(res.modalMinutes) { ArrayList() }.add(other)
                }
            }
            for ((shiftMin, peers) in nonZeroByShift) {
                if (peers.size < 2 || peers.size * 2 <= sourceIds.size) continue
                var agreeingPairFound = false
                outer@ for (i in 0 until peers.size) {
                    for (j in i + 1 until peers.size) {
                        val between = cachedCompare(peers[i], peers[j])
                        if (between != null && between.isStrong && between.modalMinutes == 0) {
                            agreeingPairFound = true
                            break@outer
                        }
                    }
                }
                if (agreeingPairFound) {
                    // If target is +60 min late relative to consensus, suggested offset to apply is -60.
                    suggestions[target] = -shiftMin
                    break
                }
            }
        }
        return suggestions
    }
}
