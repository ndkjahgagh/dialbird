package com.dialbird.app

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.ui.guide.ReplayGuideFilterPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplayGuideFilterPolicyTest {
    @Test
    fun filtersToCatchupCapableChannelsWithEligibleProgramsOnly() {
        val now = 1_700_100_000L
        val catchupCh = ChannelEntity(
            channelId = "ch_replay",
            sourceId = "s1",
            streamRef = "http://provider.example/live/1.ts",
            title = "Replay Sports",
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 3,
        )
        val liveOnlyCh = ChannelEntity(
            channelId = "ch_live_only",
            sourceId = "s1",
            streamRef = "http://provider.example/live/2.ts",
            title = "Live Only",
            hasCatchup = false,
        )
        val pastEligible = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "replay",
            startEpochSec = now - 3600L,
            endEpochSec = now - 1800L,
            title = "Earlier Game",
        )
        val futureProg = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "replay",
            startEpochSec = now + 3600L,
            endEpochSec = now + 7200L,
            title = "Upcoming",
        )
        val res = ReplayGuideFilterPolicy.filterCatchupChannelsAndPrograms(
            channels = listOf(catchupCh, liveOnlyCh),
            programsByChannelId = mapOf(
                catchupCh.channelId to listOf(futureProg, pastEligible),
                liveOnlyCh.channelId to listOf(pastEligible),
            ),
            nowEpochSec = now,
            isCatchupAvailable = StreamUrlResolver::isCatchupAvailable,
        )
        assertEquals(listOf("ch_replay"), res.channels.map { it.channelId })
        assertEquals(listOf("Earlier Game"), res.programsByChannelId["ch_replay"]?.map { it.title })
    }

    @Test
    fun computesHalfHourStepOffsetClampedToGuideWindowBounds() {
        val slotFloor = 1_700_100_000L
        assertEquals(-4, ReplayGuideFilterPolicy.computeRestoreStepOffset(slotFloor - 7200L, slotFloor, minStep = -144, maxStep = 288))
        assertEquals(-144, ReplayGuideFilterPolicy.computeRestoreStepOffset(slotFloor - 500_000L, slotFloor, minStep = -144, maxStep = 288))
        assertEquals(0, ReplayGuideFilterPolicy.computeRestoreStepOffset(slotFloor + 300L, slotFloor, minStep = -144, maxStep = 288))
    }
}
