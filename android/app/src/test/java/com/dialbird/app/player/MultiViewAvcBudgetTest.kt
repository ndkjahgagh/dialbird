package com.dialbird.app.player

import com.dialbird.app.player.MultiViewAvcBudget.Load
import com.dialbird.app.player.MultiViewAvcBudget.Order
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiViewAvcBudgetTest {
    @Test
    fun fourWaySelectionDependsOnTheStreamAndFocusInsteadOfTileNumber() {
        val hd = MultiViewAvcBudget.load(1280, 720, 25f) { null }
        val sd = MultiViewAvcBudget.load(854, 480, 25f) { null }
        for (focus in 0..3) {
            for (order in listOf(0..3, 3 downTo 0)) {
                for (load in listOf(sd, hd, Load.HEAVY)) {
                    val budget = MultiViewAvcBudget()
                    val chosen = order.associateWith { budget.select(Any(), 4, it == focus, load) }
                    assertEquals(Order.HARDWARE, chosen[focus])
                    val count = chosen.values.count { it == Order.SOFTWARE_FIRST }
                    if (load == Load.HEAVY) assertEquals(1, chosen.values.count { it == Order.HARDWARE_FIRST })
                    assertEquals(when (load) {
                        Load.SMALL -> 2
                        Load.MEDIUM -> 1
                        Load.HEAVY -> 0
                    }, count)
                }
            }
        }
    }

    @Test
    fun fourConcurrentRequestsShareOneBudgetBeforeCodecInitializationCompletes() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val gate = CyclicBarrier(4)
            for ((load, expected) in listOf(Load.MEDIUM to 1, Load.SMALL to 2)) {
                val budget = MultiViewAvcBudget()
                val futures = (0..3).map { index ->
                    executor.submit<Order> {
                        gate.await(5, TimeUnit.SECONDS)
                        budget.select(Any(), 4, index == 2, load)
                    }
                }
                val results = futures.map { it.get(10, TimeUnit.SECONDS) }
                assertEquals(Order.HARDWARE, results[2])
                assertEquals(expected, results.count { it == Order.SOFTWARE_FIRST })
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun retainedRendererUsesCurrentLayoutAndFocusAtEveryCodecSelection() {
        val budget = MultiViewAvcBudget()
        val owner = Any()
        assertEquals(Order.HARDWARE, budget.select(owner, 3, false, Load.MEDIUM))
        assertEquals(Order.SOFTWARE_FIRST, budget.select(owner, 4, false, Load.MEDIUM))
        assertEquals(Order.HARDWARE, budget.select(owner, 4, true, Load.MEDIUM))
        assertEquals(Order.SOFTWARE_FIRST, budget.select(owner, 4, false, Load.MEDIUM))
        assertEquals(Order.HARDWARE, budget.select(owner, 3, false, Load.MEDIUM))
        assertEquals(Order.HARDWARE, budget.select(owner, 2, false, Load.SMALL))
    }

    @Test
    fun heavyFallbackWorksWithoutDependingOnWhichTileOpensLast() {
        val budget = MultiViewAvcBudget()
        val peer = Any()
        val last = Any()
        assertEquals(Order.HARDWARE_FIRST, budget.select(last, 4, false, Load.HEAVY))
        assertEquals(Order.HARDWARE, budget.select(peer, 4, false, Load.HEAVY))
        budget.initialized(last, Load.HEAVY)
        assertEquals(Order.HARDWARE, budget.select(peer, 4, false, Load.SMALL))
        budget.initialized(last, null)
        assertEquals(Order.SOFTWARE_FIRST, budget.select(peer, 4, false, Load.SMALL))
        assertEquals(Order.HARDWARE, budget.select(last, 4, false, Load.HEAVY))
    }

    @Test
    fun simultaneousWatchdogRetriesMustRespectPendingAndActiveCpuUsage() {
        val budget = MultiViewAvcBudget()
        val first = Any()
        val second = Any()
        assertEquals(Order.SOFTWARE_FIRST, budget.select(first, 4, true, Load.HEAVY, retry = true))
        assertEquals(Order.HARDWARE, budget.select(second, 4, false, Load.HEAVY, retry = true))
        budget.initialized(first, Load.HEAVY)
        assertEquals(Order.HARDWARE, budget.select(second, 4, false, Load.SMALL, retry = true))
        budget.release(first)
        assertEquals(Order.SOFTWARE_FIRST, budget.select(second, 4, false, Load.HEAVY, retry = true))
    }

    @Test
    fun fallbackFailureAndLateReleaseCannotLeakOrStealTheNewPlayersReservation() {
        val budget = MultiViewAvcBudget()
        val old = Any()
        val replacement = Any()
        val peer = Any()
        assertEquals(Order.SOFTWARE_FIRST, budget.select(old, 4, false, Load.MEDIUM))
        assertEquals(Order.HARDWARE, budget.select(peer, 4, false, Load.SMALL))
        budget.initialized(old, null) // Software init failed and hardware succeeded.
        assertEquals(Order.SOFTWARE_FIRST, budget.select(replacement, 4, false, Load.MEDIUM))
        budget.release(old)
        assertEquals(Order.HARDWARE, budget.select(peer, 4, false, Load.SMALL))
        budget.release(replacement)
        assertEquals(Order.SOFTWARE_FIRST, budget.select(peer, 4, false, Load.SMALL))
    }

    @Test
    fun highRateOrMixedSizesNeverShareTwoSoftwareDecoders() {
        val regular = MultiViewAvcBudget.load(1280, 720, 29.97f) { null }
        val heavy = MultiViewAvcBudget.load(1280, 720, 59.94f) { null }
        val small = MultiViewAvcBudget.load(720, 576, 25f) { null }
        assertEquals(Load.SMALL, small)
        assertEquals(Load.HEAVY, heavy)
        assertEquals(Load.MEDIUM, regular)
        for (first in Load.values()) {
            val budget = MultiViewAvcBudget()
            budget.initialized(Any(), first)
            for (second in Load.values()) {
                val order = budget.select(Any(), 4, false, second)
                assertTrue(order == Order.HARDWARE || (first == small && second == small))
            }
        }
    }
}
