package com.dialbird.app.apple

import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class AppleViewerCapacityLeasesTest {
    @Test
    fun supersededAcquireNeverReleasesNewerGenerationOrFiresStalePreemption() {
        val capacity = StreamCapacity(clockMs = { 10_000L })
        val leases = AppleViewerCapacityLeases(capacity = capacity)
        val quota = ProviderQuota(account = "prov-1", limit = 1)
        var gen1Preempted = 0
        var gen2Preempted = 0

        val gen1 = leases.beginOpen(0)
        val token1 = leases.capacityOwner(0)
        assertEquals(
            AppleViewerCapacityLeases.AcquireResult.ACQUIRED,
            leases.acquire(0, gen1, quota, isAudible = { true }, onPreempted = { gen1Preempted++ }),
        )
        assertTrue(capacity.owns(token1))
        assertEquals(SlotLeaseState.HELD, leases.leaseState(0))

        // Supersede slot 0 with a new generation and acquire a distinct token.
        val gen2 = leases.beginOpen(0)
        val token2 = leases.capacityOwner(0)
        assertNotSame(token1, token2)
        assertEquals(
            AppleViewerCapacityLeases.AcquireResult.ACQUIRED,
            leases.acquire(0, gen2, quota, isAudible = { true }, onPreempted = { gen2Preempted++ }),
        )
        assertTrue(capacity.owns(token2))
        assertEquals(SlotLeaseState.HELD, leases.leaseState(0))

        // Stale releaseIfCurrent(gen1) must NOT disturb gen2.
        leases.releaseIfCurrent(0, gen1)
        assertTrue(capacity.owns(token2))
        assertEquals(SlotLeaseState.HELD, leases.leaseState(0))
        assertEquals(0, gen1Preempted)
        assertEquals(0, gen2Preempted)

        // Late superseded acquire for gen1 returns SUPERSEDED without touching gen2.
        assertEquals(
            AppleViewerCapacityLeases.AcquireResult.SUPERSEDED,
            leases.acquire(0, gen1, quota, isAudible = { true }, onPreempted = { gen1Preempted++ }),
        )
        assertTrue(capacity.owns(token2))
        assertEquals(SlotLeaseState.HELD, leases.leaseState(0))

        leases.forget(0)
        assertFalse(capacity.owns(token2))
        assertEquals(SlotLeaseState.UNMETERED, leases.leaseState(0))
    }
}
