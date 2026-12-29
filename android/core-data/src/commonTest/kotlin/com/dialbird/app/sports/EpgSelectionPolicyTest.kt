package com.dialbird.app.sports

import com.dialbird.app.data.db.EpgProgramEntity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertSame

class EpgSelectionPolicyTest {
    private fun row(start: Long, end: Long, id: Long = 0L) = EpgProgramEntity(
        id = id, sourceId = "test", tvgIdLower = "tv", startEpochSec = start, endEpochSec = end, title = "Show",
    )

    @Test
    fun adjacentShowBeatsOverlapAndEqualStartsKeepInputOrder() {
        val current = row(0, 60, 42)
        val adjacent = row(60, 120, 43)
        val overlap = row(20, 80)
        val rows = listOf(overlap, adjacent, current, row(0, 50, 1), row(60, 100, 2))
        val selected = EpgSelectionPolicy.selectCurrentAndNext(rows, 30)
        assertSame(current, selected.first)
        assertSame(adjacent, selected.second)
        assertSame(overlap, EpgSelectionPolicy.selectCurrentAndNext(listOf(current, overlap), 30).second)
    }

    @Test
    fun unsortedSchedulesMatchStableSortIncludingGapsTiesAndExpiredPrograms() {
        val random = Random(391)
        repeat(500) {
            val rows = List(random.nextInt(100)) { id ->
                val start = random.nextLong(-10, 11)
                row(start, start + random.nextLong(1, 20), id.toLong())
            }
            val now = random.nextLong(-15, 35)
            val active = rows.filter { it.endEpochSec > now }.sortedBy { it.startEpochSec }
            val current = active.firstOrNull { it.startEpochSec <= now }
            val next = if (current == null) active.firstOrNull() else {
                active.firstOrNull { it.startEpochSec >= current.endEpochSec }
                    ?: active.firstOrNull { it.startEpochSec > current.startEpochSec }
            }
            val actual = EpgSelectionPolicy.selectCurrentAndNext(rows, now)
            assertSame(current, actual.first)
            assertSame(next, actual.second)
        }
    }
}
