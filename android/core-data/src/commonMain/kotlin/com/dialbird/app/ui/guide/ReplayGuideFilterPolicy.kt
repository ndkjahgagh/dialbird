package com.dialbird.app.ui.guide

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity

data class ReplayFilterResult(
    val channels: List<ChannelEntity>,
    val programsByChannelId: Map<String, List<EpgProgramEntity>>,
)

/**
 * Pure catch-up / replay guide filtering and focus-window restoration math for TV Guide `Replays` mode.
 */
object ReplayGuideFilterPolicy {
    fun filterCatchupChannelsAndPrograms(
        channels: List<ChannelEntity>,
        programsByChannelId: Map<String, List<EpgProgramEntity>>,
        nowEpochSec: Long,
        isCatchupAvailable: (ChannelEntity, EpgProgramEntity, Long) -> Boolean,
    ): ReplayFilterResult {
        if (channels.isEmpty()) return ReplayFilterResult(emptyList(), emptyMap())
        val seenIds = HashSet<String>(channels.size)
        val keptChannels = ArrayList<ChannelEntity>()
        val keptPrograms = LinkedHashMap<String, List<EpgProgramEntity>>()
        for (ch in channels) {
            if (!ch.hasCatchup) continue
            if (!seenIds.add(ch.channelId)) continue
            val eligible = programsByChannelId[ch.channelId]
                .orEmpty()
                .filter { prog -> isCatchupAvailable(ch, prog, nowEpochSec) }
                .sortedBy { it.startEpochSec }
            if (eligible.isNotEmpty()) {
                keptChannels.add(ch)
                keptPrograms[ch.channelId] = eligible
            }
        }
        return ReplayFilterResult(
            channels = keptChannels,
            programsByChannelId = keptPrograms,
        )
    }

    /**
     * Computes the 30-minute timeline step offset needed so [programStartSec] is visible inside
     * the restored TV Guide timeline window when backing out of catch-up playback.
     */
    fun computeRestoreStepOffset(
        programStartSec: Long,
        slotFloorSec: Long,
        minStep: Int,
        maxStep: Int,
    ): Int {
        val lo = minOf(minStep, maxStep).toLong()
        val hi = maxOf(minStep, maxStep).toLong()
        // Compute floor division safely in Long space before clamping and converting to Int (P1-47).
        val q = floorDivSafe(programStartSec, slotFloorSec, 1800L)
        return q.coerceIn(lo, hi).toInt()
    }

    private fun floorDivSafe(a: Long, b: Long, divisor: Long): Long {
        // Avoid Long overflow on (a - b) when epochs are extreme.
        val qa = floorDiv(a, divisor)
        val qb = floorDiv(b, divisor)
        val ra = a - qa * divisor
        val rb = b - qb * divisor
        val remDiff = ra - rb
        return (qa - qb) + if (remDiff < 0L) -1L else 0L
    }

    private fun floorDiv(x: Long, d: Long): Long {
        var q = x / d
        val r = x - q * d
        if (r < 0L) q--
        return q
    }
}
