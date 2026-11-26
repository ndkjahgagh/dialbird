package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity

/** Keeps only the current and next programme for each channel between bounded Room reads. */
internal class GuideSummaryCache(private val channels: List<ChannelEntity>) {
    private val refreshTimes = HashMap<String, Long>()
    private val summaries = HashMap<String, List<EpgProgramEntity>>()
    private var nextRefresh = Long.MIN_VALUE
    private var lastClock = Long.MIN_VALUE

    fun refresh(
        now: Long,
        load: (List<ChannelEntity>, Long, Long) -> Map<String, List<EpgProgramEntity>>,
    ): Map<String, List<EpgProgramEntity>>? {
        val clockMovedBack = now < lastClock
        lastClock = now
        if (!clockMovedBack && now < nextRefresh) return null

        val due = channels.filter { clockMovedBack || (refreshTimes[it.channelId] ?: Long.MIN_VALUE) <= now }
        for (batch in due.chunked(96)) {
            val rows = load(batch, now, now + SEARCH_HORIZON)
            for (channel in batch) {
                val (current, next) = EpgSelectionPolicy.selectCurrentAndNext(rows[channel.channelId].orEmpty(), now)
                if (current == null && next == null) summaries.remove(channel.channelId)
                else summaries[channel.channelId] = listOfNotNull(current, next)
                // During a gap, refill when the first future programme starts. For an empty
                // guide, periodically check for rows entering the rolling search horizon.
                val boundary = current?.endEpochSec ?: next?.startEpochSec ?: Long.MAX_VALUE
                refreshTimes[channel.channelId] = if (next == null) minOf(now + 3600L, boundary) else boundary
            }
        }
        nextRefresh = refreshTimes.values.minOrNull() ?: Long.MAX_VALUE
        return summaries.toMap()
    }

    fun delayMillis(now: Long): Long = (nextRefresh - now).coerceIn(1L, 60L) * 1000L

    private companion object {
        const val SEARCH_HORIZON = 18 * 3600L
    }
}
