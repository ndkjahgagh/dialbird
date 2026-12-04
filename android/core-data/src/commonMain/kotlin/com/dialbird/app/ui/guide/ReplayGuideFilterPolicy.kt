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
        val keptChannels = ArrayList<ChannelEntity>()
        val keptPrograms = LinkedHashMap<String, List<EpgProgramEntity>>()
        for (ch in channels) {
            if (!ch.hasCatchup) continue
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
        val diff = programStartSec - slotFloorSec
        var q = diff / 1800L
        if (diff < 0L && q * 1800L != diff) q--
        return q.toInt().coerceIn(minStep, maxStep)
    }
}
