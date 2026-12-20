package com.dialbird.app.player

import com.dialbird.app.player.MultiViewAvcBudget.Load
import com.dialbird.app.player.MultiViewAvcBudget.Order
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiViewAvcBudgetTest {
    @Test
    fun g17BalancesBoundedHdAndSdButReservesOnlyOneHeavySoftwareDecoder() {
        val level31 = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel31
        val sd = MultiViewAvcBudget.load(854, 480, 25f) { null }
        val hd = MultiViewAvcBudget.load(1280, 720, -1f) { level31 }
        val unknown = MultiViewAvcBudget.load(1280, 720, -1f) { null }
        val highRate = MultiViewAvcBudget.load(1280, 720, 59.94f) { null }
        for (focus in 0..3) {
            for (order in listOf(0..3, 3 downTo 0)) {
                for (load in listOf(sd, hd, unknown, highRate)) {
                    val budget = MultiViewAvcBudget(tclG17 = true)
                    val chosen = order.associateWith { budget.select(Any(), 4, it == focus, load) }
                    assertEquals(Order.HARDWARE, chosen[focus])
                    val expected = if (load == Load.HEAVY) 1 else 2
                    assertEquals(expected, chosen.values.count { it == Order.SOFTWARE_FIRST })
                    assertEquals(4 - expected, chosen.values.count { it == Order.HARDWARE })
                }
            }
        }
    }

    @Test
    fun g17MixesSmallAndMediumWithNoHeavyPeerOrThirdReservation() {
        for (first in Load.values()) {
            for (second in Load.values()) {
                val budget = MultiViewAvcBudget(tclG17 = true)
                val owner = Any()
                budget.initialized(owner, first)
                val peer = Any()
                val pair = first != Load.HEAVY && second != Load.HEAVY
                assertEquals(
                    if (pair) Order.SOFTWARE_FIRST else Order.HARDWARE,
                    budget.select(peer, 4, false, second),
                )
                if (pair) {
                    assertEquals(Order.HARDWARE, budget.select(Any(), 4, false, Load.SMALL))
                    budget.release(owner)
                    assertEquals(Order.SOFTWARE_FIRST, budget.select(Any(), 4, false, first))
                }
            }
        }
    }

    @Test
    fun g17KeepsFocusedAndSmallerLayoutsOnHardwareAndHonorsWatchdogBudget() {
        assertTrue(MultiViewAvcBudget.isTclG17("tcl", "g17"))
        assertFalse(MultiViewAvcBudget.isTclG17("TCL", "G18"))
        assertFalse(MultiViewAvcBudget.isTclG17("Other", "G17"))
        val budget = MultiViewAvcBudget(tclG17 = true)
        for (load in Load.values()) {
            assertEquals(Order.HARDWARE, budget.select(Any(), 2, false, load))
            assertEquals(Order.HARDWARE, budget.select(Any(), 3, false, load))
            assertEquals(Order.HARDWARE, budget.select(Any(), 4, true, load))
        }
        val owner = Any()
        assertEquals(Order.SOFTWARE_FIRST, budget.select(owner, 4, false, Load.HEAVY))
        assertEquals(Order.HARDWARE, budget.select(Any(), 4, false, Load.HEAVY, retry = true))
        assertEquals(Order.HARDWARE, budget.select(Any(), 4, false, Load.MEDIUM, retry = true))
        budget.initialized(owner, null)
        assertEquals(Order.SOFTWARE_FIRST, budget.select(Any(), 4, false, Load.MEDIUM))
    }

    @Test
    fun adaptive480pAppliesOnlyToSmartScaledG17SecondariesInFourWayLayouts() {
        val base = MultiViewTileVideoCap(960, 540, 30, 2_500_000)
        val small = MultiViewTileVideoCap(640, 360, 24, 800_000)
        assertEquals(MultiViewTileVideoCap(854, 480, 30, 2_500_000), adaptiveGridCap(base, true, 4, false, true))
        assertEquals(small, adaptiveGridCap(small, true, 4, false, true))
        assertEquals(base, adaptiveGridCap(base, true, 4, true, true))
        assertEquals(base, adaptiveGridCap(base, true, 2, false, true))
        assertEquals(base, adaptiveGridCap(base, true, 3, false, true))
        assertEquals(base, adaptiveGridCap(base, true, 4, false, false))
        assertEquals(base, adaptiveGridCap(base, false, 4, false, true))
    }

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
