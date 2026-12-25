package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class M3uRawFastPathPolicyTest {

    @Test
    fun discardedFallbackDisablesRawLineupDigestPersistence() {
        assertTrue(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = false,
                discardedFallback = false,
                hasUnresolvedIds = false,
                hasRawChunks = true,
                sawSaturatedSortOrder = false,
            ),
        )
        // DATA-1(a): When Chunk 0 import_fallback rows are discarded in finishGroups(),
        // rawLineupDigest MUST NOT be persisted even if adjusted == false.
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = false,
                discardedFallback = true,
                hasUnresolvedIds = false,
                hasRawChunks = true,
                sawSaturatedSortOrder = false,
            ),
        )
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = true,
                discardedFallback = false,
                hasUnresolvedIds = false,
                hasRawChunks = true,
                sawSaturatedSortOrder = false,
            ),
        )
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = true,
                adjusted = false,
                discardedFallback = false,
                hasUnresolvedIds = false,
                hasRawChunks = true,
                sawSaturatedSortOrder = false,
            ),
        )
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = false,
                discardedFallback = false,
                hasUnresolvedIds = true,
                hasRawChunks = true,
                sawSaturatedSortOrder = false,
            ),
        )
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = false,
                discardedFallback = false,
                hasUnresolvedIds = false,
                hasRawChunks = false,
                sawSaturatedSortOrder = false,
            ),
        )
        // DATA-1(b): Any candidate reaching sortOrder >= 999_999 disables raw digest persistence.
        assertFalse(
            SourcePlaylistIngest.canPersistRawLineupDigest(
                truncated = false,
                adjusted = false,
                discardedFallback = false,
                hasUnresolvedIds = false,
                hasRawChunks = true,
                sawSaturatedSortOrder = true,
            ),
        )
    }

    @Test
    fun sortOrderSaturationDisablesRawFastPathAndPrefixAdoption() {
        assertEquals(999_999, SmartChannelMapper.MAX_SORT_ORDER_INDEX)

        assertFalse(SourcePlaylistIngest.isSaturatedSortOrder(0))
        assertFalse(SourcePlaylistIngest.isSaturatedSortOrder(999_998))
        assertTrue(SourcePlaylistIngest.isSaturatedSortOrder(999_999))
        assertTrue(SourcePlaylistIngest.isSaturatedSortOrder(1_000_000))

        assertFalse(SourcePlaylistIngest.canAdoptStoredPrefix(-1))
        assertTrue(SourcePlaylistIngest.canAdoptStoredPrefix(0))
        assertTrue(SourcePlaylistIngest.canAdoptStoredPrefix(499))
        assertTrue(SourcePlaylistIngest.canAdoptStoredPrefix(999_998))
        assertFalse(SourcePlaylistIngest.canAdoptStoredPrefix(999_999))
        assertFalse(SourcePlaylistIngest.canAdoptStoredPrefix(1_000_000))

        val src = PlaylistSourceEntity(
            id = "sat-src",
            name = "Large",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val mapper = SmartChannelMapper.streamingMapper(src, 1_750_000_000L, UserMarketPrefs())
        fun mapAt(order: Int) = assertNotNull(
            mapper(
                MappedChannelCandidate(
                    streamRef = "https://cdn.example.com/live/$order.ts",
                    tvgId = "ch$order",
                    tvgName = "Channel $order",
                    title = "Channel $order",
                    rawGroup = "General",
                    channelNumber = null,
                    logoUrl = "",
                    sortOrder = order,
                ),
            ),
        )
        assertEquals(999_998, mapAt(999_998).sortOrder % 1_000_000)
        assertEquals(999_999, mapAt(999_999).sortOrder % 1_000_000)
        assertEquals(999_999, mapAt(1_000_050).sortOrder % 1_000_000)
    }

    @Test
    fun rawConfigHashUsesLocalCalendarDateInsteadOfUtcDay() {
        val nyZone = TimeZone.of("America/New_York")
        // 2026-01-15 18:30 EST vs 2026-01-15 19:30 EST (crosses UTC midnight, same local day)
        val beforeUtcMidnight = Instant.parse("2026-01-15T23:30:00Z").epochSeconds
        val afterUtcMidnightSameLocalDay = Instant.parse("2026-01-16T00:30:00Z").epochSeconds
        // 2026-01-16 00:30 EST (crosses local midnight)
        val afterLocalMidnight = Instant.parse("2026-01-16T05:30:00Z").epochSeconds

        val dateBefore = SourcePlaylistIngest.localCalendarDateString(beforeUtcMidnight, nyZone)
        val dateAfterUtc = SourcePlaylistIngest.localCalendarDateString(afterUtcMidnightSameLocalDay, nyZone)
        val dateAfterLocal = SourcePlaylistIngest.localCalendarDateString(afterLocalMidnight, nyZone)

        assertEquals("2026-01-15", dateBefore)
        assertEquals("2026-01-15", dateAfterUtc)
        assertEquals("2026-01-16", dateAfterLocal)

        fun smartHash(localDate: String): String = SourcePlaylistIngest.computeM3uRawConfigHash(
            sourceId = "s1",
            streamStorageKey = "k1",
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            includeUnmatchedGroups = false,
            allowedGroupKeys = emptySet(),
            rawFilterDsl = "",
            udpxyBase = null,
            allowLanM3u = false,
            marketPrefsFingerprint = "fp",
            syncLocalDate = localDate,
        )
        assertEquals(smartHash(dateBefore), smartHash(dateAfterUtc))
        assertNotEquals(smartHash(dateAfterUtc), smartHash(dateAfterLocal))

        fun curatedHash(localDate: String): String = SourcePlaylistIngest.computeM3uRawConfigHash(
            sourceId = "s1",
            streamStorageKey = "k1",
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            includeUnmatchedGroups = false,
            allowedGroupKeys = emptySet(),
            rawFilterDsl = "",
            udpxyBase = null,
            allowLanM3u = false,
            marketPrefsFingerprint = "fp",
            syncLocalDate = localDate,
        )
        assertEquals(curatedHash(dateBefore), curatedHash(dateAfterLocal))
    }
}
