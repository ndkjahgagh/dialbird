package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.EpgProgramEntity

/**
 * Generates synthetic interval EPG blocks for unmapped 24/7 channels (Tier 2A #18), enabling Reminders and Auto-DVR rules when providers omit XMLTV.
 */
object DummyEpgGenerator {
    fun generateBlocks(
        sourceId: String,
        tvgIdLower: String,
        channelTitle: String,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        blockDurationSec: Long = 3_600L,
    ): List<EpgProgramEntity> {
        val dur = blockDurationSec.coerceIn(900L, 4L * 3600L)
        if (windowEndEpochSec <= windowStartEpochSec) return emptyList()
        val alignedStart = (windowStartEpochSec / dur) * dur
        val cleanTitle = channelTitle.trim().ifEmpty { tvgIdLower }
        val out = ArrayList<EpgProgramEntity>()
        var cursor = alignedStart
        while (cursor < windowEndEpochSec && out.size < 96) {
            val end = cursor + dur
            if (end > windowStartEpochSec) {
                out.add(
                    EpgProgramEntity(
                        sourceId = sourceId,
                        tvgIdLower = tvgIdLower,
                        startEpochSec = cursor,
                        endEpochSec = end,
                        title = cleanTitle,
                        category = "Live",
                        isLive = true,
                    ),
                )
            }
            cursor = end
        }
        return out
    }
}
