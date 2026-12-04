package com.dialbird.app

import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideHealthPolicyTest {
    private fun source(
        id: String = "src_1",
        name: String = "Main Provider",
        lastSyncEpochSec: Long = 1_700_000_000L,
        lastSyncEpgCount: Int = 120,
        lastSyncError: String = "",
    ) = PlaylistSourceEntity(
        id = id,
        name = name,
        sourceType = "XTREAM",
        classificationMode = "RAW_PROVIDER_SMART_FILTER",
        enabled = true,
        lastSyncEpochSec = lastSyncEpochSec,
        lastSyncChannelCount = 50,
        lastSyncEpgCount = lastSyncEpgCount,
        lastSyncError = lastSyncError,
    )

    @Test
    fun reportsImportingGuideWhileSyncIsRunning() {
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(source()),
            entriesBySourceId = mapOf(
                "src_1" to SourceGuideHealthEntry(
                    sourceId = "src_1",
                    sourceName = "Main Provider",
                    lastPlaylistSyncEpochSec = 1_700_000_000L,
                    lastGuideSuccessEpochSec = 1_699_990_000L,
                ),
            ),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 50,
            totalGuidePrograms = 120,
            isSyncing = true,
            nowEpochSec = 1_700_000_100L,
        )
        assertEquals(GuideHealthStatus.IMPORTING_GUIDE, summary.status)
        assertTrue(summary.shouldShowBanner)
        assertEquals(1_700_000_000L, summary.latestPlaylistSyncEpochSec)
    }

    @Test
    fun reportsNoGuideConfiguredWhenSourceHasNoEpgAndZeroPrograms() {
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(source(lastSyncEpgCount = 0)),
            entriesBySourceId = mapOf(
                "src_1" to SourceGuideHealthEntry(
                    sourceId = "src_1",
                    sourceName = "Main Provider",
                    lastPlaylistSyncEpochSec = 1_700_000_000L,
                    epgConfigured = false,
                    programsParsedRaw = 0,
                    programsKept = 0,
                ),
            ),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 50,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_700_000_100L,
        )
        assertEquals(GuideHealthStatus.NO_GUIDE_CONFIGURED, summary.status)
        assertTrue(summary.shouldShowBanner)
    }

    @Test
    fun reportsNoChannelsMatchedWhenXmltvParsedProgramsButZeroMatched() {
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(source(lastSyncEpgCount = 0)),
            entriesBySourceId = mapOf(
                "src_1" to SourceGuideHealthEntry(
                    sourceId = "src_1",
                    sourceName = "Main Provider",
                    lastPlaylistSyncEpochSec = 1_700_000_000L,
                    lastGuideAttemptEpochSec = 1_700_000_050L,
                    lastGuideSuccessEpochSec = 1_700_000_050L,
                    epgConfigured = true,
                    programsParsedRaw = 420,
                    programsUnmatchedChannel = 420,
                    programsKept = 0,
                ),
            ),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 50,
            totalGuidePrograms = 0,
            isSyncing = false,
            nowEpochSec = 1_700_000_100L,
        )
        assertEquals(GuideHealthStatus.NO_CHANNELS_MATCHED, summary.status)
        assertTrue(summary.shouldShowBanner)
        assertEquals(listOf("Main Provider"), summary.affectedSourceNames)
    }

    @Test
    fun reportsGuideStaleOnFailureOrOldAgeWhileKeepingPriorProgramsAndPlaylistTime() {
        val staleTs = 1_700_000_000L
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(source(lastSyncEpgCount = 240)),
            entriesBySourceId = mapOf(
                "src_1" to SourceGuideHealthEntry(
                    sourceId = "src_1",
                    sourceName = "Main Provider",
                    lastPlaylistSyncEpochSec = 1_700_100_000L,
                    lastGuideAttemptEpochSec = 1_700_100_000L,
                    lastGuideSuccessEpochSec = staleTs,
                    lastGuideError = "HTTP 503",
                    epgConfigured = true,
                    programsKept = 240,
                ),
            ),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 50,
            totalGuidePrograms = 240,
            isSyncing = false,
            nowEpochSec = 1_700_100_000L,
        )
        assertEquals(GuideHealthStatus.GUIDE_STALE, summary.status)
        assertTrue(summary.shouldShowBanner)
        assertEquals("HTTP 503", summary.errorSummary)
        assertEquals(1_700_100_000L, summary.latestPlaylistSyncEpochSec)
        assertEquals(staleTs, summary.latestGuideSyncEpochSec)
        assertEquals(240, summary.totalGuideProgramsKept)
    }

    @Test
    fun extraEpgSourcePopulatingListingsAvoidsNoGuideFalsePositive() {
        val summary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(source(lastSyncEpgCount = 0)),
            entriesBySourceId = mapOf(
                "src_1" to SourceGuideHealthEntry(
                    sourceId = "src_1",
                    sourceName = "Main Provider",
                    epgConfigured = false,
                    programsKept = 0,
                ),
            ),
            extraEpgSources = listOf(
                ExtraEpgSourceEntity(
                    id = "x_1",
                    name = "Custom XMLTV",
                    epgUrl = "",
                    enabled = true,
                    lastSyncEpochSec = 1_700_000_000L,
                    programCount = 800,
                ),
            ),
            totalVisibleChannels = 50,
            totalGuidePrograms = 800,
            isSyncing = false,
            nowEpochSec = 1_700_000_100L,
        )
        assertEquals(GuideHealthStatus.HEALTHY, summary.status)
        assertFalse(summary.shouldShowBanner)
    }
}
