package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.SportsReplayEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SportsReplayDedupTest {
    private val january = 1_705_276_800L // 2024-01-15
    private val december = 1_734_220_800L // 2024-12-15

    private fun replay(id: String, title: String, added: Long, source: String = "s1") = SportsReplayEntity(
        replayId = id,
        sourceId = source,
        categoryName = "NBA Replays",
        title = title,
        streamRef = "ref-$id",
        addedEpochSec = added,
    )

    private fun kept(vararg replays: SportsReplayEntity): Set<String> =
        SportsReplayFilter.deduplicateReplays(replays.toList(), mapOf("s1" to 0, "s2" to 1)).map { it.replayId }.toSet()

    @Test
    fun gamesOfTheSameYearStaySeparateWhenTheirUploadDaysDiffer() {
        val title = "Lakers vs Celtics (2024)"
        assertEquals(setOf("jan", "dec"), kept(replay("jan", title, january), replay("dec", title, december)))
        assertNotEquals(
            SportsReplayFilter.canonicalReplayKey(title, "NBA Replays", january),
            SportsReplayFilter.canonicalReplayKey(title, "NBA Replays", december),
        )
    }

    @Test
    fun copiesUploadedOnTheSameDayStillMerge() {
        val title = "Lakers vs Celtics (2024)"
        assertEquals(setOf("b"), kept(replay("a", title, january), replay("b", title, january + 3_600L, source = "s2")))
    }

    @Test
    fun undatedCopyJoinsAGameOfItsOwnYearOnly() {
        val dated = replay("dated", "Lakers vs Celtics (2024)", january)
        assertEquals(setOf("dated"), kept(replay("copy", "Lakers vs Celtics (2024)", 0L, source = "s2"), dated))
        assertEquals(setOf("dated", "other"), kept(replay("other", "Lakers vs Celtics (2023)", 0L, source = "s2"), dated))
        assertEquals(setOf("dated"), kept(replay("plain", "Lakers vs Celtics", 0L, source = "s2"), dated))
    }

    @Test
    fun fullTitleDatesIgnoreTheUploadDay() {
        val title = "Lakers vs Celtics 2024-01-14"
        assertEquals(
            setOf("late"),
            kept(replay("early", title, january), replay("late", title, december, source = "s2")),
        )
    }
}
