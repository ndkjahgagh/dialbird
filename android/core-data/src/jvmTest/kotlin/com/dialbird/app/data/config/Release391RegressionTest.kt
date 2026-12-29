package com.dialbird.app.data.config

import com.dialbird.app.data.db.ProgramOffsetSampleRow
import com.dialbird.app.data.ingest.GuideOffsetSuggester
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.ChannelQualityPeerPolicy
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Release391RegressionTest {
    @Test fun followLimitNeverEvictsAnotherProfile() {
        val prefs = InMemoryPreferencesStore()
        val full = (1..ConfigBackupCodec.MAX_FOLLOWED_PROGRAMMES).map {
            FollowedProgrammeRule(id = "a$it", profileId = "a", titleQuery = "News $it")
        }
        UxPreferencesStore.replaceFollowedProgrammesAll(prefs, full)
        val (added, active) = UxPreferencesStore.toggleFollowedProgramme(
            prefs, "b", "A movie", null, createRule = { error("No space to add") },
        )
        assertNull(added)
        assertTrue(active.isEmpty())
        assertEquals(full, UxPreferencesStore.readFollowedProgrammes(prefs, "a"))
    }

    @Test fun oldWatchlistCopiesCannotRemoveAProviderRestrictionAtTheSameRevision() {
        val entry = VodWatchlistItem(itemKey = "iptv_movie:s:1", sourceId = "s", itemKind = "iptv_movie",
            itemId = "1", title = "A film", updatedAtEpochMs = 30, isAdult = true)
        val current = UserSyncPayload(vodWatchlist = listOf(entry))
        val old = UserSyncPayload(vodWatchlist = listOf(entry.copy(isAdult = null)))
        for ((a, b) in listOf(current to old, old to current)) {
            assertEquals(true, UserSyncRepository.mergeSyncPayloads(a, b).vodWatchlist.single().isAdult)
        }
    }

    @Test fun splitGuideClocksDoNotProduceOpposingCorrections() {
        val samples = (1..4).flatMap { src ->
            (1..60).map { ProgramOffsetSampleRow("s$src", "tv$it", "Morning", if (src <= 2) 3600 else 7200) }
        }
        assertTrue(GuideOffsetSuggester.suggestOffsets(samples).isEmpty())
        assertEquals(mapOf("s3" to -60), GuideOffsetSuggester.suggestOffsets(samples.filter { it.sourceId != "s4" }))
    }

    @Test fun explicitEventYearsOverrideNearestDate() {
        val now = LocalDate(2026, 12, 26)
        for (date in listOf("Dec 26, 2025", "26 December 2025")) {
            assertFalse(SmartChannelMapper.isActiveDynamicEvent("Bears vs Packers $date", refDate = now))
        }
        assertTrue(SmartChannelMapper.isActiveDynamicEvent("Bears vs Packers Dec 26, 2026", refDate = now))
    }

    @Test fun verifiedLowRateAndBareResolutionNeverAdvertiseSixty() {
        assertEquals("FHD · 30fps", ChannelQualityPeerPolicy.inferQualityLabel("60fps", 1080, 30, channelFpsTier = 2))
        assertEquals("FHD", ChannelQualityPeerPolicy.inferQualityLabel("FHD", 1080, channelFpsTier = 2))
    }

    @Test fun longFlagQueriesPreserveMissingAndEmptyValues() {
        val query = "flag&".repeat(4096) + "empty=&value=ok"
        val url = checkNotNull("https://example.invalid/live?$query".toParsedHttpUrlOrNull())
        assertEquals(4098, url.querySize)
        assertNull(url.queryParameterValue(4095))
        assertEquals("", url.queryParameterValue(4096))
        assertEquals("ok", url.queryParameterValue(4097))
    }
}
