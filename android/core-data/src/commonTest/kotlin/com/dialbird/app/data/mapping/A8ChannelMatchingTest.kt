package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DedupRow
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.sports.UserMarketPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class A8ChannelMatchingTest {
    private fun key(title: String, group: String = "", bucket: String = "Live TV", cs: String = "", net: String = ""): String =
        SmartChannelMapper.canonicalChannelIdentity("id1", title, group, bucket, "visible", cs, net).first

    @Test
    fun decoratedHeadingsAndEmptyQualitySlotsAreDroppedWithoutDroppingRealBrackets() {
        assertTrue(SmartChannelMapper.isDividerOrPlaceholder("✦●✦ KIDS ✦●✦"))
        assertTrue(SmartChannelMapper.isDividerOrPlaceholder("✦●✦|BE| SPORTS ✦●✦"))
        assertTrue(SmartChannelMapper.isDividerOrPlaceholder("UK| ✦●✦ KIDS HD ✦●✦"))
        assertTrue(SmartChannelMapper.isDividerOrPlaceholder("♫♫ MUSIC ♫♫"))
        assertTrue(SmartChannelMapper.isDividerOrPlaceholder("NHL | 4K -"))
        assertFalse(SmartChannelMapper.isDividerOrPlaceholder("(MX) (IZ) Canal 12 (Ensenada)"))
        assertFalse(SmartChannelMapper.isDividerOrPlaceholder("🇺🇸 ESPN 🇺🇸"))
    }

    @Test
    fun regionalGroupPrefixesNeverResolveAsAmericanSamoaOrAfghanistan() {
        assertEquals("FR", CountryChannelFilter.detectFromGroup("INT | France"))
        assertEquals("SE", CountryChannelFilter.detectFromGroup("EU | SWEDEN"))
        assertEquals("US", CountryChannelFilter.detectFromGroup("AM | USA"))
        assertEquals("PK", CountryChannelFilter.detectFromGroup("AS | PAKISTAN"))
        assertNull(CountryChannelFilter.detectFromGroup("AF | DSTV"))
        assertNull(CountryChannelFilter.detectFromGroup("AS | UNKNOWN"))
        assertNull(CountryChannelFilter.detectFromGroup("NA| PPV & LIVE EVENTS"))
        assertNull(CountryChannelFilter.detectFromGroup("AR| Arabic"))
        assertEquals("AR", CountryChannelFilter.detectFromGroup("ARG| News"))

        // Known untagged title inherits group country, while leading unknown tag suppresses group country.
        assertEquals("lin:SYFY@FR", key("SYFY HEVC", group = "INT | France"))
        assertNotEquals(key("SYFY HEVC", group = "INT | France"), key("SYFY HD", group = "AM | USA"))
        assertEquals(key("SW| TV3", group = "EU | SWEDEN"), key("SW| TV3", group = "INT | Scandinavia"))
    }

    @Test
    fun countryTagsLeadingCountryWordLetterDigitGapAndSportsFoldUnifyKeys() {
        val frColon = key("FR: W9")
        val frPipe = key("FR| W9")
        val vip = key("VIP: W9")
        val bare = key("W9")
        val ukDash = key("UK-Gold")
        val ukPipe = key("UK| Gold")
        val tvSp = key("TV 8")
        val tvNo = key("TV8")
        val skyPl = key("UK| Sky Sports Main Event")
        val skySg = key("UK: Sky Sport Main Event")
        val noWord = key("NO V SPORT 1", group = "Norway")
        val noPipe = key("NO| V Sport 1", group = "Norway")
        assertEquals("lin:W9@FR", frColon, "FR: W9 -> $frColon")
        assertEquals(frColon, frPipe, "FR: W9 ($frColon) vs FR| W9 ($frPipe)")
        assertEquals(vip, bare, "VIP: W9 ($vip) vs W9 ($bare)")
        assertEquals(ukDash, ukPipe, "UK-Gold ($ukDash) vs UK| Gold ($ukPipe)")
        assertEquals("lin:TV8", tvSp, "TV 8 -> $tvSp")
        assertEquals(tvSp, tvNo, "TV 8 ($tvSp) vs TV8 ($tvNo)")
        assertEquals("HBO", SmartChannelMapper.stripLeadingLinearPrefix("TV- HBO"))
        assertEquals("HBO", SmartChannelMapper.stripLeadingLinearPrefix("TV - HBO"))
        assertEquals("ESPN", SmartChannelMapper.stripLeadingLinearPrefix("US-P| |US| ESPN"))
        assertEquals("BBC", SmartChannelMapper.stripLeadingLinearPrefix("UK.VIP: BBC"))
        assertEquals("TV 8", SmartChannelMapper.stripLeadingLinearPrefix("TV 8"))
        assertEquals(skyPl, skySg, "Sky Sports ($skyPl) vs Sky Sport ($skySg)")
        assertEquals(noWord, noPipe, "NO V SPORT 1 ($noWord) vs NO| V Sport 1 ($noPipe)")
    }

    @Test
    fun meaningfulNoiseWordsArePreservedWhileFpsAndBackupPhrasesAreStripped() {
        assertNotEquals(key("CBC 30:"), key("CBC HD"))
        assertNotEquals(key("Event 30"), key("Event 60"))
        assertNotEquals(key("RTL"), key("RTL UP"))
        assertNotEquals(key("Sony"), key("Sony PAL"))
        assertNotEquals(key("Nova"), key("Nova S"))
        assertNotEquals(key("Calcio Bar A1"), key("Calcio Bar A2"))
        assertEquals(key("TSN 1 [BACK-UP]"), key("TSN 1"))
        assertEquals(key("TSN 1 BACK UP"), key("TSN 1"))
        assertEquals(key("ESPN 60 FPS"), key("ESPN"))
        assertEquals(key("ESPN 30 FPS"), key("ESPN"))
        assertEquals(key("SBS Viceland National"), key("SBS Viceland"))
    }

    @Test
    fun subchannelsAndCallSignPriorityAndNetworkDetectionWorkTogether() {
        assertEquals("cs:KALB-D2", key("KALB-DT2 CBS", cs = "KALB"))
        assertEquals("cs:WABC-D2", key("WABC-CD2 ABC", cs = "WABC"))
        assertEquals("cs:WABC-D3", key("WABC-LD3 FOX", cs = "WABC"))
        assertNotEquals(key("KALB NBC", cs = "KALB"), key("KALB-DT2 CBS", cs = "KALB"))
        assertEquals("MYTV", SmartChannelMapper.detectNetwork("", "WMYT MyTV 55", ""))
        assertEquals("METV", SmartChannelMapper.detectNetwork("", "KMEV MeTV", ""))
        assertEquals("TELEMUNDO", SmartChannelMapper.detectNetwork("", "WNJU Telemundo", ""))
        assertEquals("ION", SmartChannelMapper.detectNetwork("", "WPXN Ion", ""))
        assertEquals("UNIMAS", SmartChannelMapper.detectNetwork("", "WFUT UniMas", ""))
        assertEquals("UNIVISION", SmartChannelMapper.detectNetwork("", "WXTV Univision", ""))
        assertEquals("KICU", SmartChannelMapper.resolveCallSign("KTVU Plus (KICU-TV)", "", "", false, null))
        assertEquals("", SmartChannelMapper.extractCallSign("WILDEST WISH TV", "", allowAmbiguous = false))
        assertEquals("WISH", SmartChannelMapper.extractCallSign("WISH-TV 8", "", allowAmbiguous = false))
    }

    @Test
    fun dedupSplitsConflictingNetworksSharingOneCallSign() {
        val sources = mapOf(
            "s1" to PlaylistSourceEntity("s1", "S1", "M3U_PLAYLIST", ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, 10),
        )
        val rows = listOf(
            DedupRow("nbc", "s1", "cs:KALB", "visible", "Local TV", 1, 1080, 1, "KALB NBC"),
            DedupRow("cbs", "s1", "cs:KALB", "visible", "Local TV", 1, 720, 2, "KALB CBS"),
            DedupRow("bare", "s1", "cs:KALB", "visible", "Local TV", 1, 720, 3, "KALB HD"),
        )
        val diffs = SmartChannelMapper.computeDeduplicationRowDiffs(rows, sources).toMap()
        assertNull(diffs["nbc"])
        assertNull(diffs["cbs"])
        assertEquals("standby", diffs["bare"])
    }

    @Test
    fun p26_backupSuggestionAndFailoverAndEpgCountryAndEventAtWordGuards() {
        // P26-01: "united" must not alias to "us".
        assertFalse("us" in BackupSuggestionEngine.tokenizeForJaccard("United Sports"))
        // P26-02: "+1" / "+" markers and conflicting countries are rejected in backup suggestions.
        val espn = ChannelEntity("e1", "s1", "r1", title = "US| ESPN HD", canonicalKey = "lin:ESPN")
        val espnPlus = ChannelEntity("e2", "s2", "r2", title = "US| ESPN+ HD", canonicalKey = "lin:ESPN PLUS")
        val espnUk = ChannelEntity("e3", "s2", "r3", title = "UK| ESPN HD", canonicalKey = "lin:ESPN@UK")
        val espnAlt = ChannelEntity("e4", "s2", "r4", title = "US| ESPN FHD", canonicalKey = "lin:ESPN")
        val suggested = BackupSuggestionEngine.suggestBackups(espn, listOf(espnPlus, espnUk, espnAlt))
        assertEquals(listOf("e4"), suggested.map { it.channel.channelId })

        // P26-03: +1 time-shift variant rejected as automatic failover peer for national network.
        val bbc = ChannelEntity("b1", "s1", "r1", title = "TNT", canonicalKey = "lin:TNT", secondaryNetworkKey = "net:TNT")
        val bbcPlus1 = ChannelEntity("b2", "s2", "r2", title = "TNT +1", canonicalKey = "lin:TNT PLUS1", secondaryNetworkKey = "net:TNT")
        assertTrue(SmartChannelMapper.selectFailoverPeers(bbc, listOf(bbcPlus1), emptyMap()).isEmpty())

        // P26-04: lowercase word suffixes like "_in" / "-at" must not become countries, while "_us" stays US.
        assertEquals("US", SmartChannelMapper.normalizeEpgIdentity("espn_us")?.countryCode)
        assertNull(SmartChannelMapper.normalizeEpgIdentity("tune_in")?.countryCode)
        assertNull(SmartChannelMapper.normalizeEpgIdentity("live-at")?.countryCode)

        // P26-05: clock/time words after "at" are not sports matchups.
        assertFalse(SmartChannelMapper.isNamedProviderEvent("News at 10"))
        assertFalse(SmartChannelMapper.isNamedProviderEvent("Sports Live at 8pm"))
        assertFalse(SmartChannelMapper.isNamedProviderEvent("Match at 19:00"))
        assertTrue(SmartChannelMapper.isNamedProviderEvent("Rangers at Bruins"))
    }

    @Test
    fun previousKeyCompatibilityPreservesOldBookingsAndParentalLocks() {
        val ch = ChannelEntity(
            channelId = "ch1",
            sourceId = "s1",
            streamRef = "r1",
            title = "Nova S HD",
            rawGroup = "EU | Entertainment",
            bucket = "Entertainment",
            canonicalKey = key("Nova S HD", group = "EU | Entertainment", bucket = "Entertainment"),
        )
        val prev = ChannelFeedKeys.previousCanonicalKey(ch)
        assertEquals("lin:NOVA", prev)
        assertEquals("lin:NOVA S", ch.canonicalKey)
        assertTrue(ChannelFeedKeys.isBookedChannel(ch, "ch1", "s1", prev))
        val rules = ParentRules(enabled = true, channels = setOf("efeed:$prev"))
        assertFalse(rules.allows(ch))
        assertTrue(rules.isChannelLocked(ch, mapOf(ch.canonicalKey to setOf(ch.channelId))))
        val cleared = rules.toggleChannelLock(ch, mapOf(ch.canonicalKey to setOf(ch.channelId)))
        assertFalse(cleared.isChannelLocked(ch, mapOf(ch.canonicalKey to setOf(ch.channelId))))
    }

    @Test
    fun recomputeStoredRowIdentityUpgrades380AndEmptyKeysWithoutOverwritingCustomKeys() {
        val source = PlaylistSourceEntity("s1", "S1", "M3U_PLAYLIST", ClassificationMode.CURATED_PASSTHROUGH.name, 10)
        val matcher = SmartChannelMapper.compileMarketMatcher(UserMarketPrefs())

        val legacy380 = ChannelEntity(
            channelId = "ch1",
            sourceId = "s1",
            streamRef = "r1",
            title = "Nova S HD",
            rawGroup = "EU | Entertainment",
            bucket = "Entertainment",
            canonicalKey = "lin:NOVA",
        )
        assertEquals("lin:NOVA S", SmartChannelMapper.recomputeStoredRowIdentity(source, legacy380, matcher)?.canonicalKey)

        val emptyKey = legacy380.copy(canonicalKey = "")
        assertEquals("lin:NOVA S", SmartChannelMapper.recomputeStoredRowIdentity(source, emptyKey, matcher)?.canonicalKey)

        val regionlessLegacy = ChannelEntity(
            channelId = "ch2",
            sourceId = "s1",
            streamRef = "r2",
            title = "FR: W9",
            rawGroup = "INT | France",
            bucket = "Live TV",
            canonicalKey = "lin:FR W9",
        )
        assertEquals("lin:FR W9@FR", SmartChannelMapper.legacyCanonicalKey380(regionlessLegacy))
        assertEquals("lin:W9@FR", SmartChannelMapper.recomputeStoredRowIdentity(source, regionlessLegacy, matcher)?.canonicalKey)

        val synthetic = legacy380.copy(canonicalKey = "rec-test-123")
        assertNull(SmartChannelMapper.recomputeStoredRowIdentity(source, synthetic, matcher))
    }
}
