package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.withDispatcharrConnectionPolicy
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.ingest.DispatcharrRefreshAction
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.mapping.SmartChannelMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatcharrPoliciesTest {

    @Test
    fun onlyManualOverridesSetASourceLimit() {
        assertEquals(DispatcharrConnectionBudget.SERVER_MANAGED, DispatcharrConnectionBudget.effective(null))
        assertEquals(1, DispatcharrConnectionBudget.effective(0))
        assertEquals(2, DispatcharrConnectionBudget.effective(2))
        assertEquals(5, DispatcharrConnectionBudget.effective(9))
    }

    private val legacy = PlaylistSourceEntity(
        id = "tv", name = "TV", sourceType = "DISPATCHARR",
        classificationMode = "CURATED_PASSTHROUGH", maxConnections = 2,
    )
    private val auto = SourceSecrets(dispatcharrUrl = "http://dispatcharr.local")

    @Test
    fun savedAutoRowsForgetDerivedLimitsWithoutNeedingDiscovery() {
        for (oldLimit in listOf(null, 1, 2, 5, 9, 101)) {
            val row = legacy.copy(providerConnectionLimit = oldLimit)
            val upgraded = row.withDispatcharrConnectionPolicy { auto }
            assertEquals(legacy.copy(maxConnections = DispatcharrConnectionBudget.SERVER_MANAGED), upgraded)
            assertEquals(upgraded, upgraded.withDispatcharrConnectionPolicy { auto })
            assertEquals(legacy, upgraded.withDispatcharrConnectionPolicy { auto.copy(configuredMaxConnections = 2) })
        }
    }

    @Test
    fun upgradePreservesManualLimitsAndUnavailableAccounts() {
        val manual = auto.copy(configuredMaxConnections = 2)
        assertEquals(legacy, legacy.withDispatcharrConnectionPolicy { manual })
        val clamped = legacy.copy(providerConnectionLimit = 2)
        assertEquals(legacy.copy(maxConnections = 4), clamped.withDispatcharrConnectionPolicy {
            manual.copy(configuredMaxConnections = 4)
        })
        assertEquals(legacy, legacy.withDispatcharrConnectionPolicy { error("locked") })
        assertEquals(legacy, legacy.withDispatcharrConnectionPolicy { SourceSecrets() })
        val other = legacy.copy(sourceType = "XTREAM", providerConnectionLimit = 2)
        assertEquals(other, other.withDispatcharrConnectionPolicy { auto })
    }

    @Test
    fun refreshPolicyBranches() {
        val now = 1_000_000L
        val fresh = now - 60L
        val stale = now - DispatcharrRefreshPolicy.EPG_MAX_AGE_SEC
        // Changed fingerprint
        assertEquals(DispatcharrRefreshAction.FULL_SOURCE_SYNC, DispatcharrRefreshPolicy.decide("a", "b", true, fresh, now, false))
        assertEquals(DispatcharrRefreshAction.DEFER, DispatcharrRefreshPolicy.decide("a", "b", true, fresh, now, true))
        // Never synced (blank fingerprint, no rows) counts as changed
        assertEquals(DispatcharrRefreshAction.FULL_SOURCE_SYNC, DispatcharrRefreshPolicy.decide("", "a", false, 0L, now, false))
        assertEquals(DispatcharrRefreshAction.DEFER, DispatcharrRefreshPolicy.decide("", "a", false, 0L, now, true))
        // Synced to zero channels (empty profile / all streams foreign-origin) with an unchanged fingerprint: no
        // full re-sync every tick, and no guide refresh because nothing can carry programmes.
        assertEquals(DispatcharrRefreshAction.NONE, DispatcharrRefreshPolicy.decide("a", "a", false, fresh, now, false))
        assertEquals(DispatcharrRefreshAction.NONE, DispatcharrRefreshPolicy.decide("a", "a", false, stale, now, false))
        assertEquals(DispatcharrRefreshAction.NONE, DispatcharrRefreshPolicy.decide("a", "a", false, 0L, now, false))
        // ...but a changed fingerprint on an empty source still re-syncs
        assertEquals(DispatcharrRefreshAction.FULL_SOURCE_SYNC, DispatcharrRefreshPolicy.decide("a", "b", false, fresh, now, false))
        // Unchanged + stale guide
        assertEquals(DispatcharrRefreshAction.EPG_ONLY, DispatcharrRefreshPolicy.decide("a", "a", true, stale, now, false))
        assertEquals(DispatcharrRefreshAction.DEFER, DispatcharrRefreshPolicy.decide("a", "a", true, stale, now, true))
        assertEquals(DispatcharrRefreshAction.EPG_ONLY, DispatcharrRefreshPolicy.decide("a", "a", true, 0L, now, false))
        // Clock skew (last sync in the future) refreshes the guide
        assertEquals(DispatcharrRefreshAction.EPG_ONLY, DispatcharrRefreshPolicy.decide("a", "a", true, now + 600L, now, false))
        // Unchanged + fresh guide
        assertEquals(DispatcharrRefreshAction.NONE, DispatcharrRefreshPolicy.decide("a", "a", true, fresh, now, false))
        assertEquals(DispatcharrRefreshAction.NONE, DispatcharrRefreshPolicy.decide("a", "a", true, fresh, now, true))
    }

    private fun source(id: String, type: String, priority: Int = 0) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = type,
        classificationMode = "CURATED_PASSTHROUGH",
        priority = priority,
    )

    private fun ch(id: String, sourceId: String, title: String, canon: String) = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "http://example.invalid/$id",
        title = title,
        canonicalKey = canon,
        visibility = "visible",
        bucket = "Locals",
    )

    @Test
    fun failoverBlocksSameServerDispatcharrHopAndAllowsDistinctServerOrM3u() {
        val sources = listOf(
            source("dsp1", "DISPATCHARR"),
            source("dsp2", "DISPATCHARR"),
            source("m3u", "M3U_PLAYLIST", priority = 1),
        ).associateBy { it.id }
        val types = sources.mapValues { it.value.sourceType }
        val target = ch("t", "dsp1", "Example NBC 2", "dsp:t")
        val sameSrc = ch("a", "dsp1", "Example NBC 2", "dsp:a")
        val otherDsp = ch("b", "dsp2", "Example NBC 2", "dsp:b")
        val m3uPeer = ch("c", "m3u", "Example NBC 2", "lin:EXAMPLE NBC 2")

        // P1-47: Same-server Dispatcharr hop is redundant, while failover to a second distinct
        // Dispatcharr server (dsp2) or non-Dispatcharr peer (m3u) is permitted.
        assertTrue(DispatcharrFailoverPolicy.isRedundantHop(target, sameSrc, types))
        assertFalse(DispatcharrFailoverPolicy.isRedundantHop(target, otherDsp, types))
        assertFalse(DispatcharrFailoverPolicy.isRedundantHop(target, m3uPeer, types))
        assertFalse(DispatcharrFailoverPolicy.isRedundantHop(m3uPeer, target, types))

        val peers = SmartChannelMapper.selectFailoverPeers(target, listOf(sameSrc, otherDsp, m3uPeer), sources)
        assertTrue("Same-server Dispatcharr channel must be excluded", "a" !in peers.map { it.channelId })
        assertEquals(setOf("b", "c"), peers.map { it.channelId }.toSet())

        // A non-Dispatcharr target may still fail over onto a Dispatcharr channel.
        val m3uTarget = ch("m", "m3u", "Example NBC 2", "lin:EXAMPLE NBC 2")
        val peersForM3u = SmartChannelMapper.selectFailoverPeers(m3uTarget, listOf(target, otherDsp), sources)
        assertTrue(peersForM3u.map { it.channelId }.containsAll(listOf("t", "b")))
    }
}
