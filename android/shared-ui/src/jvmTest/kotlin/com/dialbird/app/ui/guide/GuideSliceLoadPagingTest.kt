package com.dialbird.app.ui.guide

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GuideSliceLoadPagingTest {
    private val channels = List(100) { index ->
        ChannelEntity(
            channelId = "ch-$index",
            sourceId = "src",
            streamRef = "https://example.invalid/$index.ts",
            tvgId = "ch$index.tv",
            tvgIdLower = "ch$index.tv",
            title = "Channel $index",
            visibility = "visible",
        )
    }
    private val windowStart = 1_000_000L
    private val windowEnd = windowStart + 10_800L

    /** A 12-row viewport with the bottom row focused, as when Down is held. */
    private data class Viewport(val firstRow: Int, val focusedRow: Int = firstRow + 11)

    private inner class Grid(scope: TestScope, private val loadMs: Long, private val failures: Int = 0) {
        val viewport = MutableStateFlow(Viewport(0))
        val cache = GuideWindowSliceCache()
        val requests = mutableListOf<List<String>>()
        var pending = emptySet<String>()
        var failed = emptySet<String>()

        init {
            scope.backgroundScope.launch {
                collectGuideSliceLoads(
                    ranges = viewport.map { v ->
                        guideSliceLoadRange(v.firstRow, v.firstRow + 11, channels.lastIndex, "ch-${v.focusedRow}", v.focusedRow)
                    },
                    channels = channels,
                    channelById = { id -> channels.firstOrNull { it.channelId == id } },
                    sliceCache = cache,
                    windowStartSec = windowStart,
                    windowEndSec = windowEnd,
                    onPendingChanged = { ids, isPending -> pending = if (isPending) pending + ids else pending - ids },
                    onLoadFinished = { ids, isFailed -> failed = if (isFailed) failed + ids else failed - ids },
                    load = { missing, _, _ ->
                        requests += missing.map { it.channelId }
                        delay(loadMs)
                        if (requests.size <= failures) error("query failed")
                        emptyMap<String, List<EpgProgramEntity>>()
                    },
                )
            }
        }

        fun isLoaded(row: Int) = cache.isCovered("ch-$row", windowStart, windowEnd)
    }

    private fun assertHeldDownLoadsByPage(loadMs: Long) = runTest {
        val grid = Grid(this, loadMs)
        runCurrent()
        assertEquals("the first load is immediate", 1, grid.requests.size)
        for (row in 1..30) {
            delay(50L)
            grid.viewport.value = Viewport(row)
        }
        // Before the user pauses, every visible row is already loaded.
        runCurrent()
        for (row in 30..41) assertTrue("row $row", grid.isLoaded(row))
        assertEquals(listOf(24, 8, 8, 8), grid.requests.map { it.size })
        assertEquals("no row is requested twice", 48, grid.requests.flatten().toSet().size)
        assertTrue(grid.pending.isEmpty())
    }

    @Test
    fun holdingDownWithLoadsSlowerThanKeyRepeatLoadsEachPageOnce() = assertHeldDownLoadsByPage(loadMs = 60L)

    @Test
    fun holdingDownWithFastLoadsDoesNotQueryOncePerRow() = assertHeldDownLoadsByPage(loadMs = 10L)

    @Test
    fun rangeAlwaysCoversTheViewportAndItsMargin() {
        for (first in 0..88) {
            val range = guideSliceLoadRange(first, first + 11, channels.lastIndex, null, null)
            assertTrue(range.firstIdx in 0..(first - 5).coerceAtLeast(0))
            assertTrue(range.lastIdx in (first + 16).coerceAtMost(99)..99)
            assertTrue(range.lastIdx - range.firstIdx + 1 <= 12 + 10 + 14)
        }
        val empty = guideSliceLoadRange(0, 12, lastChannelIdx = -1, focusedChannelId = null, focusedRowIdx = null)
        assertTrue(empty.firstIdx > empty.lastIdx)
    }

    @Test
    fun focusOnlyChangesTheRangeWhenItsRowIsOutside() {
        val inside = guideSliceLoadRange(0, 11, channels.lastIndex, "ch-3", 3)
        assertEquals(inside, guideSliceLoadRange(0, 11, channels.lastIndex, "ch-4", 4))
        assertNull(inside.offRangeFocusedId)
        assertNull(guideSliceLoadRange(0, 11, channels.lastIndex, "gone", null).offRangeFocusedId)
        assertEquals("ch-70", guideSliceLoadRange(0, 11, channels.lastIndex, "ch-70", 70).offRangeFocusedId)
    }

    @Test
    fun focusedRowOutsideTheRangeIsLoadedToo() = runTest {
        val grid = Grid(this, loadMs = 10L)
        runCurrent()
        delay(20L)
        grid.viewport.value = Viewport(0, focusedRow = 70)
        delay(20L)
        assertEquals(listOf("ch-70"), grid.requests.last())
        assertTrue(grid.isLoaded(70))
    }

    @Test
    fun supersededLoadStopsShowingItsRowsAsPending() = runTest {
        val grid = Grid(this, loadMs = 60L)
        runCurrent()
        assertTrue("ch-0" in grid.pending)
        grid.viewport.value = Viewport(60)
        runCurrent()
        assertFalse("ch-0" in grid.pending)
        assertTrue("ch-60" in grid.pending)
        delay(100L)
        assertTrue(grid.pending.isEmpty())
        assertTrue(grid.isLoaded(60))
        assertFalse(grid.isLoaded(0))
    }

    @Test
    fun failedLoadIsReportedAndNotCached() = runTest {
        val grid = Grid(this, loadMs = 10L, failures = Int.MAX_VALUE)
        runCurrent()
        delay(20L)
        assertTrue("ch-0" in grid.failed)
        assertTrue(grid.pending.isEmpty())
        assertFalse(grid.isLoaded(0))
    }

    @Test
    fun failedLoadRecoversWhileTheRangeStaysTheSame() = runTest {
        val grid = Grid(this, loadMs = 10L, failures = 1)
        runCurrent()
        delay(20L)
        assertTrue("ch-0" in grid.failed)
        // Moving focus within the page neither restarts nor cancels the waiting retry.
        grid.viewport.value = Viewport(0, focusedRow = 5)
        runCurrent()
        assertEquals(1, grid.requests.size)
        delay(3_000L)
        assertEquals(2, grid.requests.size)
        assertEquals(grid.requests[0], grid.requests[1])
        assertTrue(grid.isLoaded(0))
        assertTrue(grid.failed.isEmpty())
        assertTrue(grid.pending.isEmpty())
    }

    @Test
    fun repeatedFailuresStopRetryingAndStayReported() = runTest {
        val grid = Grid(this, loadMs = 10L, failures = Int.MAX_VALUE)
        runCurrent()
        delay(600_000L)
        assertEquals("the first load and three retries", 4, grid.requests.size)
        assertTrue("ch-0" in grid.failed)
        assertTrue(grid.pending.isEmpty())
    }

    @Test
    fun aNewRangeCancelsTheRetryOfTheOldOne() = runTest {
        val grid = Grid(this, loadMs = 10L, failures = 1)
        runCurrent()
        delay(20L)
        grid.viewport.value = Viewport(60)
        delay(60_000L)
        assertEquals(2, grid.requests.size)
        assertTrue(grid.isLoaded(60))
        assertFalse(grid.isLoaded(0))
    }
}
