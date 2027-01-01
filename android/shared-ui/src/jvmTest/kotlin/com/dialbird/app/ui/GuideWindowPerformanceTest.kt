package com.dialbird.app.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.dialbird.app.GuideResultPages
import com.dialbird.app.player.LatencyMetric
import com.dialbird.app.player.SessionPerformance
import com.dialbird.app.ui.guide.GuideSearchPositions
import com.dialbird.app.ui.guide.GuideSearchTab
import com.dialbird.app.ui.theme.LogoLoadGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideWindowPerformanceTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun dashboardReportsSamplesOnlyWhenEnabledAndClearsWithoutStoppingPlayback() {
        val metrics = SessionPerformance.local
        metrics.clear()
        metrics.record(LatencyMetric.RAPID_ZAP, 87)
        try {
            runDesktopComposeUiTest(width = 880, height = 700) {
                mainClock.autoAdvance = false
                setContent { SessionPerformanceOverlay(310, Modifier) }
                val sample = "87 / 87 / 87"
                onNodeWithText(sample, substring = true).assertDoesNotExist()
                runOnUiThread { PerformanceDisplay.enabled = true }
                mainClock.advanceTimeBy(100)
                onNodeWithText(sample, substring = true).assertIsDisplayed()
                runOnUiThread { metrics.clear() }
                mainClock.advanceTimeBy(1250)
                onNodeWithText(sample, substring = true).assertDoesNotExist()
                runOnUiThread { PerformanceDisplay.enabled = false }
                mainClock.advanceTimeBy(100)
                onNodeWithText("p95", substring = true).assertDoesNotExist()
            }
        } finally {
            PerformanceDisplay.enabled = false
            metrics.clear()
        }
    }

    @Test
    fun threeHundredThousandResultsPageJumpReverseAndRestoreAfterRefresh() {
        var constructed = 0
        val builder = GuideResultPages.Builder { key, value ->
            constructed++
            "$key/$value"
        }
        repeat(300_000) { builder.add("ch$it", it) }
        builder.add("ch299999", 7)
        val pages = builder.build(catalogRevision = 17)
        assertEquals(0, constructed)
        assertEquals(300_000, pages.size)
        val positions = GuideSearchPositions()
        val tab = GuideSearchTab.CHANNELS
        for (i in 0..299999 step 173) {
            positions.focused(tab, pages.keys, "ch$i")
            assertEquals(i, positions.target(tab, pages.keys))
            pages.prefetch(i)
            assertEquals("ch$i/$i", pages[i])
            assertTrue(pages.cachedRows <= 3 * GuideResultPages.PAGE)
        }
        val last = pages.window(0, "ch299999")
        assertEquals("ch299999/7", last.rows.last())
        assertEquals(300_000, last.total)
        assertTrue(last.rows.size <= GuideResultPages.PAGE)
        assertEquals("ch0/0", pages[0])
        positions.focused(tab, pages.keys, "ch200000")
        val reordered = GuideResultPages.Builder { key, _ -> key }
        reordered.add("ch200001", 1)
        reordered.add("ch200000", 2)
        val next = reordered.build(catalogRevision = 18)
        assertEquals(17L, last.revision)
        assertEquals(18L, next.window(0).revision)
        assertNotSame(pages.revision, next.revision)
        assertEquals(1, positions.target(tab, next.keys))
        assertEquals(0, positions.target(tab, next.keys, -1))
        assertEquals(0, positions.target(GuideSearchTab.LIBRARY, next.keys))
        assertEquals(0, positions.target(tab, listOf("replacement")))
    }

    @Test
    fun frameLossIgnoresLifecycleGapAndIncludesSlowFrames() {
        val meter = UiFrameMeter()
        meter.accept(0)
        repeat(47) { meter.accept((it + 1) * 20_000_000L) }
        assertEquals(UiCadence(48, 2), meter.accept(1_000_000_000L))
        meter.accept(11_000_000_000L)
        repeat(49) { meter.accept(11_000_000_000L + (it + 1) * 20_000_000L) }
        assertEquals(UiCadence(50, 0), meter.accept(12_000_000_000L))
    }

    @Test
    fun cursorHasAReservedLoadAndRecyclingReleasesSlots() = runBlocking {
        val gate = LogoLoadGate()
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<Int>()
        val jobs = List(32) { index ->
            launch { gate.run(false) { started.add(index); release.await() } }
        }
        yield()
        assertEquals(5, started.size)
        gate.run(true) { started.add(-1) }
        assertEquals(-1, started.last())
        jobs[8].cancelAndJoin()
        jobs[0].cancelAndJoin()
        yield()
        assertEquals(7, started.size)
        release.complete(Unit)
        jobs.joinAll()
        assertEquals(32, started.size)
        assertTrue(8 !in started)
    }
}
