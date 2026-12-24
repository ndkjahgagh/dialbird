package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.mapping.BackupSuggestionEngine
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Patch381EpgSyncTests {

    @Test
    fun rd1_externalBlockedGuideIdsPreventBorrowingWhenBlockedChannelWasPreFiltered() {
        val borrower = ChannelEntity(
            channelId = "bor",
            sourceId = "s1",
            streamRef = "r1",
            title = "US| AMC HD",
            rawGroup = "Movies",
            tvgIdLower = "dialbird-name:bor",
        )
        val available = setOf("amc.us")
        val resolved = EffectiveGuideIdResolver.resolveAll(
            channels = listOf(borrower),
            channelPrefs = emptyMap(),
            availableTvgIds = available,
            parentRules = ParentRules(enabled = true, unlocked = false, blockAdult = true),
            blockedGuideIds = setOf("amc.us"),
        )
        assertEquals("dialbird-name:bor", resolved["bor"])
    }

    @Test
    fun rd2_recordGroupPrefsDeletedWritesMonotonicTombstoneAndClearsUpdatedAt() {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val repo = UserSyncRepository(
                db = db,
                prefs = InMemoryPreferencesStore(),
                secretProvider = InMemorySecretStore(),
                nowMs = { 1_000L },
            )
            repo.recordGroupPrefsUpdated(listOf("News", "Sports"), timestampMs = 1_000L)
            repo.recordGroupPrefsDeleted(listOf("Sports"), timestampMs = 900L)
            val state = repo.loadTombstones()
            assertEquals(1_000L, state.groupPrefUpdatedAt["News"])
            assertNull(state.groupPrefUpdatedAt["Sports"])
            val tomb = state.groupPrefTombstones["Sports"]
            assertNotNull(tomb)
            assertTrue(tomb > 1_000L)
        } finally {
            db.close()
        }
    }

    @Test
    fun rd4_regexesAndRule3RespectTimeShiftsCallSignBoundariesAndNetworks() {
        val itvBase = ChannelEntity("itv", "s1", "r1", title = "UK | ITV", rawGroup = "UK", tvgIdLower = "dialbird-name:itv", canonicalKey = "lin:ITV@UK")
        val itvPlus1 = ChannelEntity("itv1", "s1", "r2", title = "UK | ITV +1", rawGroup = "UK", tvgIdLower = "dialbird-name:itv1", canonicalKey = "lin:ITV PLUS1@UK")
        val itvForgedCopy = ChannelEntity("itv1f", "s1", "r3", title = "UK | ITV +1", rawGroup = "UK", tvgIdLower = "dialbird-name:itv1f", canonicalKey = "lin:ITV@UK")
        val itvLive = ChannelEntity("itvl", "s2", "r4", title = "UK | ITV", rawGroup = "UK", tvgIdLower = "itv.uk", canonicalKey = "lin:ITV@UK")

        val kalbCbs = ChannelEntity("kcbs", "s1", "r5", title = "KALB CBS", rawGroup = "Local TV", tvgIdLower = "kalbcbs.us", canonicalKey = "cs:KALB")
        val kalbNbc = ChannelEntity("knbc", "s1", "r6", title = "KALB NBC", rawGroup = "Local TV", tvgIdLower = "dialbird-name:knbc", canonicalKey = "cs:KALB")

        val fakeKnew = ChannelEntity("knew", "s1", "r7", title = "KNEW NBC", rawGroup = "Local TV", tvgIdLower = "dialbird-name:knew", callSign = "KNEW", network = "NBC")
        val realWnep = ChannelEntity("wnep", "s1", "r8", title = "WNEP ABC 16", rawGroup = "Local TV", tvgIdLower = "dialbird-name:wnep", callSign = "WNEP", network = "ABC")

        val resolvedShift = EffectiveGuideIdResolver.resolveAll(
            channels = listOf(itvBase, itvPlus1, itvForgedCopy, itvLive, kalbCbs, kalbNbc, fakeKnew, realWnep),
            channelPrefs = emptyMap(),
            availableTvgIds = setOf("itv.uk", "itv.+1.uk", "itv.+12.uk", "kalbcbs.us", "skynews_nbc.uk", "abc16wnep.us"),
        )
        assertEquals("itv.uk", resolvedShift["itv"])
        assertEquals("itv.+1.uk", resolvedShift["itv1"])
        assertEquals("itv.+1.uk", resolvedShift["itv1f"]) // Must not borrow non-+1 itv.uk via Rule 3.
        assertEquals("dialbird-name:knbc", resolvedShift["knbc"]) // Must not borrow CBS guide via Rule 3.
        assertEquals("dialbird-name:knew", resolvedShift["knew"]) // "skynews_nbc.uk" must not match "KNEW".
        assertEquals("abc16wnep.us", resolvedShift["wnep"])

        val resolvedOnlyTwelve = EffectiveGuideIdResolver.resolveAll(
            channels = listOf(itvPlus1),
            channelPrefs = emptyMap(),
            availableTvgIds = setOf("itv.+12.uk"),
        )
        assertEquals("dialbird-name:itv1", resolvedOnlyTwelve["itv1"])
    }

    @Test
    fun rd4_autoDvrEvaluatorUsesEffectiveGuideIds() {
        val now = 1_750_000_000L
        val ch = ChannelEntity(
            channelId = "amc",
            sourceId = "s1",
            streamRef = "r1",
            title = "US| AMC HD",
            tvgIdLower = "dialbird-name:amc",
        )
        val prog = EpgProgramEntity(
            id = 1L,
            sourceId = "s1",
            tvgIdLower = "amc.us",
            startEpochSec = now + 3_600L,
            endEpochSec = now + 7_200L,
            title = "Late Movie Special",
        )
        val rule = AutoDvrRuleEntity(
            id = "r1",
            label = "Late Movie",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Late Movie",
            enabled = true,
        )
        val withoutEffective = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(prog),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = now,
        )
        assertTrue(withoutEffective.candidates.isEmpty())

        val withEffective = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(prog),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = now,
            effectiveGuideIds = mapOf("amc" to "amc.us"),
        )
        assertEquals(listOf("amc"), withEffective.candidates.map { it.channel.channelId })
    }

    @Test
    fun rd4_getActiveDistinctTvgIdsFiltersToEnabledPlaylistAndExtraSources() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("p_on", "On", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("p_off", "Off", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = false),
            )
            db.extraEpgSourceDao().upsert(
                ExtraEpgSourceEntity("x_on", "Extra On", "", enabled = true),
            )
            db.extraEpgSourceDao().upsert(
                ExtraEpgSourceEntity("x_off", "Extra Off", "", enabled = false),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "p_on", tvgIdLower = "on.us", startEpochSec = 100L, endEpochSec = 500L, title = "A"),
                    EpgProgramEntity(sourceId = "p_off", tvgIdLower = "off.us", startEpochSec = 100L, endEpochSec = 500L, title = "B"),
                    EpgProgramEntity(sourceId = "x_on", tvgIdLower = "xon.us", startEpochSec = 100L, endEpochSec = 500L, title = "C"),
                    EpgProgramEntity(sourceId = "x_off", tvgIdLower = "xoff.us", startEpochSec = 100L, endEpochSec = 500L, title = "D"),
                ),
            )
            val ids = db.epgProgramDao().getActiveDistinctTvgIds(200L).toSet()
            assertEquals(setOf("on.us", "xon.us"), ids)
        } finally {
            db.close()
        }
    }

    @Test
    fun rd9_backupSuggestionRejectsIncompatibleNetworksWithExactSameCsKey() {
        val nbc = ChannelEntity("n1", "s1", "r1", title = "KALB NBC HD", canonicalKey = "cs:KALB")
        val cbs = ChannelEntity("c1", "s2", "r2", title = "KALB CBS HD", canonicalKey = "cs:KALB")
        val nbcAlt = ChannelEntity("n2", "s2", "r3", title = "KALB NBC FHD", canonicalKey = "cs:KALB")
        val suggested = BackupSuggestionEngine.suggestBackups(nbc, listOf(cbs, nbcAlt))
        assertEquals(listOf("n2"), suggested.map { it.channel.channelId })
    }

    @Test
    fun rd11_hasLeadingPrefixTagAndLegacyCanonicalKey380() {
        assertFalse(CountryChannelFilter.hasLeadingPrefixTag("BBC: News"))
        assertFalse(CountryChannelFilter.hasLeadingPrefixTag("10:30 Match"))
        assertTrue(CountryChannelFilter.hasLeadingPrefixTag("FR: W9"))
        assertTrue(CountryChannelFilter.hasLeadingPrefixTag("SW| TV3"))

        val parenCh = ChannelEntity(
            channelId = "p1",
            sourceId = "s1",
            streamRef = "r1",
            title = "KTVU Plus (KICU-TV)",
            bucket = "Local TV",
            callSign = "KICU",
            canonicalKey = "cs:KICU",
        )
        assertEquals("cs:KTVU", SmartChannelMapper.legacyCanonicalKey380(parenCh))

        val newsWith381Cs = ChannelEntity(
            channelId = "n1",
            sourceId = "s1",
            streamRef = "r2",
            title = "WABC News",
            bucket = "US News",
            callSign = "WABC",
            canonicalKey = "cs:WABC",
        )
        assertEquals("lin:WABC NEWS", SmartChannelMapper.legacyCanonicalKey380(newsWith381Cs))
    }

    @Test
    fun rd12_dismissedSuggestedOffsetStaysHiddenUntilValueChanges() {
        val store = GuideHealthStore()
        store.recordSuggestedOffset("s1", -60)
        assertEquals(-60, store.snapshot()["s1"]?.suggestedEpgOffsetMinutes)

        store.dismissSuggestedOffset("s1")
        assertEquals(0, store.snapshot()["s1"]?.suggestedEpgOffsetMinutes)

        // Unchanged refresh keeps the suggestion suppressed.
        store.recordSuggestedOffset("s1", -60)
        assertEquals(0, store.snapshot()["s1"]?.suggestedEpgOffsetMinutes)

        // A genuinely different offset surfaces again.
        store.recordSuggestedOffset("s1", -120)
        assertEquals(-120, store.snapshot()["s1"]?.suggestedEpgOffsetMinutes)

        // Explicit clear resets both active and dismissed state.
        store.recordSuggestedOffset("s1", 0)
        assertEquals(0, store.snapshot()["s1"]?.suggestedEpgOffsetMinutes)
        assertEquals(0, store.snapshot()["s1"]?.dismissedSuggestedEpgOffsetMinutes)
    }

    @Test
    fun pc5_retireAllForItemClearsWatchedFlagSkipsAbandonedAndGuardsBlankOwner() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            dao.upsert(
                PlexOfflineProgressOutboxEntity("default", "u-owner", "srv-1", "ep-1", 5_000L, 10_000L, markedWatched = true, updatedAtEpochMs = 100L),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity("legacy", "", "srv-1", "ep-1", 5_000L, 10_000L, markedWatched = true, updatedAtEpochMs = 100L),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity("abandoned", "u-owner", "srv-1", "ep-1", 5_000L, 10_000L, markedWatched = true, updatedAtEpochMs = 100L, lastError = "abandoned"),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity("kid", "u-kid", "srv-1", "ep-1", 5_000L, 10_000L, markedWatched = true, updatedAtEpochMs = 100L),
            )

            // Non-owner must not retire legacy blank-UUID rows.
            dao.retireAllForItem("u-kid", "srv-1", "ep-1", 200L, 300L, includeLegacyBlankOwner = false)
            val kidRow = dao.getByKey("kid", "u-kid", "srv-1", "ep-1")
            assertEquals(300L, kidRow?.syncedAtEpochMs)
            assertEquals(false, kidRow?.markedWatched)
            assertNull(dao.getByKey("legacy", "", "srv-1", "ep-1")?.syncedAtEpochMs)

            // Owner retires own + legacy blank-UUID rows, clears markedWatched, leaves abandoned rows untouched.
            dao.retireAllForItem("u-owner", "srv-1", "ep-1", 200L, 400L, includeLegacyBlankOwner = true)
            val ownerRow = dao.getByKey("default", "u-owner", "srv-1", "ep-1")
            assertEquals(400L, ownerRow?.syncedAtEpochMs)
            assertEquals(false, ownerRow?.markedWatched)
            val legacyRow = dao.getByKey("legacy", "", "srv-1", "ep-1")
            assertEquals(400L, legacyRow?.syncedAtEpochMs)
            assertEquals(false, legacyRow?.markedWatched)
            val abandonedRow = dao.getByKey("abandoned", "u-owner", "srv-1", "ep-1")
            assertNull(abandonedRow?.syncedAtEpochMs)
            assertEquals("abandoned", abandonedRow?.lastError)
            assertEquals(true, abandonedRow?.markedWatched)
        } finally {
            db.close()
        }
    }

    @Test
    fun cat02_getSourceChannelsPageAndUpdateChannelKeysOnlyWorkViaRoom() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.channelDao()
            dao.insertBatch(
                listOf(
                    ChannelEntity("c1", "s1", "r1", title = "A", callSign = "WNEP", network = "ABC", canonicalKey = "old1"),
                    ChannelEntity("c2", "s1", "r2", title = "B", callSign = "WBRE", network = "NBC", canonicalKey = "old2"),
                ),
            )
            val p1 = dao.getSourceChannelsPage("s1", Long.MIN_VALUE, 1)
            assertEquals(1, p1.size)
            val p2 = dao.getSourceChannelsPage("s1", p1.last().pageKey, 10)
            assertEquals(1, p2.size)
            dao.updateChannelKeysOnly("c1", "new1", "sec1")
            val updated = dao.getById("c1")
            assertEquals("new1", updated?.canonicalKey)
            assertEquals("sec1", updated?.secondaryNetworkKey)
            assertEquals("WNEP", updated?.callSign)
            assertEquals("ABC", updated?.network)
        } finally {
            db.close()
        }
    }
}
