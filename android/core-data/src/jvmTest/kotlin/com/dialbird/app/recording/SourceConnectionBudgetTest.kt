package com.dialbird.app.recording

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.deviceConnectionBudget
import com.dialbird.app.data.db.hasServerManagedConnections
import com.dialbird.app.player.MultiViewBudgetPolicy
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceConnectionBudgetTest {
    private val managed = PlaylistSourceEntity(
        id = "dispatcharr",
        name = "Server",
        sourceType = "DISPATCHARR",
        classificationMode = "ORIGINAL",
        maxConnections = 0,
    )
    private val channels = (1..5).map {
        ChannelEntity(channelId = "ch$it", sourceId = managed.id, streamRef = "ref$it", title = "Channel $it")
    }

    @Test
    fun serverManagedSourceAllowsFourTilesAndOneLocalRecordingWithinDeviceLimits() {
        val sources = listOf(managed)
        assertTrue(managed.hasServerManagedConnections)
        val quota = ProviderQuota.forSource(managed.id, sources, emptyMap())
        assertEquals(5, quota.limit)
        val budget = MultiViewBudgetPolicy.computeBudget(sources, deviceDecoderCap = 8)
        assertEquals(4, budget.maxConcurrentTiles)
        assertEquals(2, MultiViewBudgetPolicy.computeBudget(sources, 2).maxConcurrentTiles)
        val tiles = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            channels, channels, sources.associateBy { it.id }, budget.maxConcurrentTiles,
            reservedByAccount = mapOf(quota.account to 1),
        )
        assertEquals(channels.take(4), tiles)

        val capacity = StreamCapacity()
        for (tile in tiles) {
            assertTrue(capacity.watch(tile, quota) { error("Recording displaced an available tile") })
        }
        assertEquals(StreamCapacity.RecordingAvailability.FREE, capacity.recordingAvailability(quota))
        assertTrue(capacity.record("recording", quota))
        assertTrue(tiles.all(capacity::owns))
        assertFalse(capacity.watch("extra", quota) {})
        assertFalse(capacity.watch("other", ProviderQuota("unrelated", 1)) {})
    }

    @Test
    fun groupedSourcesHonorTheSmallestExplicitLimitForPlayersAndRecorders() {
        val capped = managed.copy(id = "alias", maxConnections = 2)
        val sources = listOf(managed, capped)
        val groups = MultiViewBudgetPolicy.groupAccounts(sources) { SourceSecrets(sharedConnectionAccount = "shared") }
        val quota = ProviderQuota.forSource(managed.id, sources, groups)
        assertEquals(ProviderQuota.forSource(capped.id, sources, groups), quota)
        assertEquals(2, quota.limit)
        assertEquals(2, MultiViewBudgetPolicy.computeBudget(sources, 4, groups).maxConcurrentTiles)
        val tiles = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            channels, channels, sources.associateBy { it.id }, 4, groups, reservedByAccount = mapOf(quota.account to 1),
        )
        assertEquals(channels.take(1), tiles)
        assertEquals(5, ProviderQuota.forSource(managed.id, sources, emptyMap()).limit)
        assertEquals(2, ProviderQuota.forSource(capped.id, sources, emptyMap()).limit)
    }

    @Test
    fun zeroIsNotUnlimitedForOtherProvidersAndInvalidCountsStayClamped() {
        for (kind in listOf("M3U_PLAYLIST", "XTREAM", "STALKER", "HDHOMERUN", "unknown")) {
            val source = managed.copy(sourceType = kind)
            assertFalse(source.hasServerManagedConnections)
            assertEquals(1, ProviderQuota.forSource(source.id, listOf(source), emptyMap()).limit)
            assertFalse(MultiViewBudgetPolicy.computeBudget(listOf(source), 4).isMultiViewSupported)
        }
        assertEquals(1, managed.copy(maxConnections = -1).deviceConnectionBudget)
        assertEquals(5, managed.copy(maxConnections = 99).deviceConnectionBudget)
    }
}
