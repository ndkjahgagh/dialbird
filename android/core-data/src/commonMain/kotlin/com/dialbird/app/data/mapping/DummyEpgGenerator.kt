package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.EpgProgramEntity

/**
 * Generates synthetic interval EPG blocks for unmapped 24/7 channels and parses PPV title-time hints
 * (Tier 2A #18), enabling Reminders and Auto-DVR rules when providers omit XMLTV.
 */
object DummyEpgGenerator {
    private val TIME_HH_MM_RE = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""")
    private val TIME_12H_RE = Regex("""\b(1[0-2]|0?\d)(?::([0-5]\d))?\s*(am|pm)\b""", RegexOption.IGNORE_CASE)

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

    /** Extracts `(hour24, minute)` from PPV titles such as `"UFC Main Card 22:00"` or `"Boxing 8:30 PM"`. */
    fun parsePpvLocalTime(title: String): Pair<Int, Int>? {
        TIME_12H_RE.find(title)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val isPm = m.groupValues[3].equals("pm", ignoreCase = true)
            val hour24 = when {
                isPm && rawHour < 12 -> rawHour + 12
                !isPm && rawHour == 12 -> 0
                else -> rawHour
            }
            return hour24 to min
        }
        TIME_HH_MM_RE.find(title)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return@let
            val min = m.groupValues[2].toIntOrNull() ?: return@let
            return hour to min
        }
        return null
    }
}
