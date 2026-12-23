package com.dialbird.app.data

import com.dialbird.app.data.db.FtsQuerySanitizer
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UnicodeTextUtilsCommonTest {

    @Test
    fun ftsSanitizerSupportsAsciiAndNonLatinScriptsWithoutRegexCrash() {
        assertEquals("espn* news*", FtsQuerySanitizer.sanitize("ESPN* AND News*"))
        assertEquals("münchen bayern", FtsQuerySanitizer.sanitize("München / Bayern!"))
        assertEquals("спартак москва", FtsQuerySanitizer.sanitize("Спартак: Москва"))
        assertEquals("العربية أخبار", FtsQuerySanitizer.sanitize("العربية - أخبار"))
        assertEquals("東京 ニュース", FtsQuerySanitizer.sanitize("東京・ニュース"))
    }

    @Test
    fun smartChannelMapperInitializesAndHandlesUnicodeMatchupsAndIdentity() {
        assertTrue(SmartChannelMapper.isNamedProviderEvent("Houston Texans vs Dallas Cowboys"))
        assertTrue(SmartChannelMapper.isNamedProviderEvent("München vs Köln"))
        assertTrue(SmartChannelMapper.isNamedProviderEvent("UFC 310"))
        assertFalse(SmartChannelMapper.isNamedProviderEvent("Sports Documentary"))
        val (espnKey, _) = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "ch-1",
            title = "ESPN HD",
            rawGroup = "Sports",
            bucket = "US Sports",
            visibility = "visible",
            callSign = "",
            network = "ESPN",
        )
        assertTrue(espnKey.isNotEmpty())
        val (arKey, _) = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "ch-2",
            title = "العربية HD",
            rawGroup = "Arabic",
            bucket = "International",
            visibility = "visible",
            callSign = "",
            network = "",
        )
        val (otherKey, _) = SmartChannelMapper.canonicalChannelIdentity(
            channelId = "ch-2",
            title = "الجزيرة HD",
            rawGroup = "Arabic",
            bucket = "International",
            visibility = "visible",
            callSign = "",
            network = "",
        )
        assertTrue(arKey.startsWith("lin:"))
        assertTrue("العربية" in arKey)
        assertTrue(arKey != otherKey)
    }

    @Test
    fun sportsReplayFilterHandlesUnicodeNamesAndCanonicalKeys() {
        assertTrue(SportsReplayFilter.isReplayItem("Boxing Replays", "Canelo Álvarez vs Edgar Berlanga (2024)"))
        assertFalse(SportsReplayFilter.isReplayItem("Sports", "Ford v Ferrari (2019)"))
        fun replay(id: String, title: String) = SportsReplayEntity(
            replayId = id,
            sourceId = "s1",
            categoryName = "Soccer Replays",
            title = title,
            streamRef = "ref-$id",
            addedEpochSec = 1_775_000_000L,
        )
        // Quality tags are ignored, but accented letters still tell two matches apart.
        val kept = SportsReplayFilter.deduplicateReplays(
            listOf(
                replay("hd", "Bayern München vs Köln 2026-04-01 HD"),
                replay("4k", "Bayern München vs Köln 2026-04-01 4K"),
                replay("stripped", "Bayern M nchen vs K ln 2026-04-01 HD"),
            ),
            mapOf("s1" to 0),
        ).map { it.replayId }
        assertEquals(2, kept.size)
        assertTrue("stripped" in kept)
    }

    @Test
    fun titleOptimizerCleansBracketedAndUnicodeBoundaryTokens() {
        val cfg = TitleOptimizerConfig(
            enabled = true,
            stripCountryPrefixes = true,
            words = listOf("HD", "4K", "RAW", "Спорт"),
        )
        assertEquals("ESPN", TitleOptimizer.cleanSingle("US | ESPN [HD] (4K)", cfg))
        assertEquals("AHD Channel", TitleOptimizer.cleanSingle("AHD Channel", cfg))
        assertEquals("Канал", TitleOptimizer.cleanSingle("Канал Спорт", cfg))
    }

    @Test
    fun autoDvrRuleEvaluatorBoundaryAndUnicodeWordMatchingWork() {
        val re = AutoDvrRuleEvaluator.buildTeamWordBoundaryRegex("Texans")
        assertNotNull(re)
        assertTrue(re.containsMatchIn("Houston Texans Live"))
        assertFalse(re.containsMatchIn("Texansville"))

        assertTrue(UnicodeTextUtils.containsWordMatch("FC Bayern München Live", "München"))
        assertFalse(UnicodeTextUtils.containsWordMatch("Münchener Freiheit", "München"))
        assertTrue(UnicodeTextUtils.containsWordMatch("Спартак Москва", "Спартак"))
    }
}
