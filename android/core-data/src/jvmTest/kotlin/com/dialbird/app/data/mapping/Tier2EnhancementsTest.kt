package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.UdpxyRewritePolicy
import com.dialbird.app.data.db.StorageMaintenancePolicy
import com.dialbird.app.data.ingest.CommunityPlaylistAdapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Tier2EnhancementsTest {
    @Test
    fun udpxyRewriteIsStrictlyLanFencedAndHandlesAtSyntax() {
        assertNull(UdpxyRewritePolicy.rewriteIfEligible("udp://239.1.2.3:5000", "http://192.168.1.2:4022", allowPrivateLan = false))
        assertNull(UdpxyRewritePolicy.rewriteIfEligible("udp://239.1.2.3:5000", "http://8.8.8.8:4022", allowPrivateLan = true))
        assertNull(UdpxyRewritePolicy.rewriteIfEligible("udp://10.0.0.1:5000", "http://192.168.1.2:4022", allowPrivateLan = true))
        assertEquals(
            "http://192.168.1.2:4022/udp/239.1.2.3:5000",
            UdpxyRewritePolicy.rewriteIfEligible("udp://@239.1.2.3:5000", "http://192.168.1.2:4022/", allowPrivateLan = true),
        )
    }

    @Test
    fun communityAdaptersFoldDuplicatesAndRejectUnsafeUrls() {
        val txt = """
            Sports,#genre#
            ESPN,https://example.com/a.m3u8#https://example.com/b.m3u8
            ESPN,https://example.com/a.m3u8
            Local,http://127.0.0.1/secret
        """.trimIndent()
        val fromTxt = CommunityPlaylistAdapter.parseAuto(txt, allowPrivateLan = false)
        assertEquals(1, fromTxt.size)
        assertEquals(listOf("https://example.com/a.m3u8", "https://example.com/b.m3u8"), fromTxt[0].uris)

        val json = """[{"group":"News","name":"World","urls":["https://example.com/1.m3u8","http://127.0.0.1/x"]}]"""
        val fromJson = CommunityPlaylistAdapter.parseAuto(json, allowPrivateLan = false)
        assertEquals(1, fromJson.size)
        assertEquals(listOf("https://example.com/1.m3u8"), fromJson[0].uris)
    }

    @Test
    fun sourceFilterDslWorksAsExpected() {
        val filter = SourceFilterDsl.compile("group:sports; -adult; !title:promo")
        assertTrue(filter.matches("US Sports", "NBA Game"))
        assertFalse(filter.matches("Adult Sports", "Late Night"))
        assertFalse(filter.matches("US Sports", "Promo Reel"))
        assertFalse(filter.matches("Movies", "Drama"))
        assertTrue(SourceFilterDsl.isValid(""))
        assertTrue(SourceFilterDsl.isValid("news\n-shopping"))
        assertFalse(SourceFilterDsl.isValid("-"))
        assertFalse(SourceFilterDsl.isValid("group: , !"))
        assertFalse(SourceFilterDsl.isValid("a".repeat(SourceFilterDsl.MAX_EXPRESSION_LENGTH + 1)))
    }

    @Test
    fun dummyEpgGeneratesBlocks() {
        val blocks = DummyEpgGenerator.generateBlocks("s1", "ch.24x7", "Movie Loop", 0L, 10_800L, 3_600L)
        assertEquals(3, blocks.size)
    }

    @Test
    fun storageMaintenancePolicyGuardsVacuumCorrectly() {
        assertEquals(
            StorageMaintenancePolicy.VacuumEligibility.INSUFFICIENT_FREE_SPACE,
            StorageMaintenancePolicy.evaluateVacuumEligibility(databaseBytes = 100L, freelistBytes = 50L * 1024 * 1024, usableDiskBytes = 50L),
        )
        assertEquals(
            StorageMaintenancePolicy.VacuumEligibility.BELOW_SUGGESTION_THRESHOLD,
            StorageMaintenancePolicy.evaluateVacuumEligibility(databaseBytes = 100L, freelistBytes = 1024L, usableDiskBytes = 1_000L),
        )
        assertEquals(
            StorageMaintenancePolicy.VacuumEligibility.ELIGIBLE,
            StorageMaintenancePolicy.evaluateVacuumEligibility(databaseBytes = 100L, freelistBytes = 40L * 1024 * 1024, usableDiskBytes = 1_000L),
        )
        val mib = 1024L * 1024L
        assertEquals(
            StorageMaintenancePolicy.VacuumEligibility.INSUFFICIENT_MEMORY,
            StorageMaintenancePolicy.evaluateVacuumEligibility(
                databaseBytes = 80L * mib,
                freelistBytes = 40L * mib,
                usableDiskBytes = 500L * mib,
                availableRamBytes = 60L * mib, // 40 MiB compact + 32 MiB headroom = 72 MiB required
            ),
        )
        assertEquals(
            StorageMaintenancePolicy.VacuumEligibility.ELIGIBLE,
            StorageMaintenancePolicy.evaluateVacuumEligibility(
                databaseBytes = 80L * mib,
                freelistBytes = 40L * mib,
                usableDiskBytes = 500L * mib,
                availableRamBytes = 72L * mib,
            ),
        )
    }

    @Test
    fun fuzzyGuideSuggestionsRespectUnicodeAndWithholdAmbiguousMatches() {
        fun suggest(title: String, vararg ids: String) = EffectiveGuideIdResolver.suggestMappings(
            listOf("channel" to title), ids.map { it to it },
        ).singleOrNull()?.suggestedTvgId
        assertEquals("espn.us", suggest("US ESPN HD", "espn.us"))
        assertEquals("новини.ua", suggest("Новини HD", "новини.ua"))
        assertEquals("日本語.jp", suggest("日本語 HD", "日本語.jp"))
        assertNull(suggest("Kids East", "kids.west"))
        assertNull(suggest("With Music", "with.movies"))
        assertNull(suggest("ESPN", "espn.us", "espn.ca"))
        // P26-06 / P26-07: Reject arbitrary 4-letter K/W words and cross-country matches.
        assertNull(suggest("UK| Discovery", "discovery.us"))
        assertNull(suggest("Keep Music", "keep.movies"))
    }

    @Test
    fun fuzzyEpgRemapperMatchesExactCallsignAndJaccard() {
        val proposed = EffectiveGuideIdResolver.suggestMappings(
            unmappedChannels = listOf(
                "c1" to "US ESPN HD",
                "c2" to "DFW WFAA Local News",
            ),
            epgCandidates = listOf(
                "espn.us" to "ESPN",
                "wfaa.us" to "WFAA ABC 8",
            ),
        )
        assertEquals(2, proposed.size)
        assertEquals("espn.us", proposed.first { it.channelId == "c1" }.suggestedTvgId)
        assertNotNull(proposed.firstOrNull { it.channelId == "c2" && it.suggestedTvgId == "wfaa.us" })
    }
}
