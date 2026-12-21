package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SourceType
import kotlin.test.Test
import kotlin.test.assertEquals

class TitleOptimizerTest {
    @Test
    fun removesProviderTagsAndKeepsStationIdentity() {
        val cleaner = TitleOptimizer.compile(TitleOptimizerConfig())
        val cases = mapOf(
            "VIP - ESPN 4k" to "ESPN",
            "🔥 VIP ┃ US| ESPN2 [FHD] H.265 60 FPS ⚡" to "ESPN2",
            "🇬🇧 UK: Sky Sports F1 (2160p) • HDR10" to "Sky Sports F1",
            "[VIP] |US| WABC-DT 7.1 (New York) HD" to "WABC-DT 7.1 (New York)",
            "US | ESPN+ 4K UHD [60FPS]" to "ESPN+",
            "BBC One +1 [HEVC]" to "BBC One +1",
            "HBO (East - HD)" to "HBO (East)",
            "FR: Canal+ HD" to "Canal+",
            "VIP | 24/7 News (West) - H264" to "24/7 News (West)",
            "DASHD TV / VIPER 2" to "DASHD TV / VIPER 2",
            "WWE Raw HD" to "WWE Raw",
            "USA Network" to "USA Network",
            "Канал 1 [HD]" to "Канал 1",
            "ESPN 2 60" to "ESPN 2 60",
            "HD 4K VIP" to "HD 4K VIP",
        )
        for ((name, expected) in cases) {
            assertEquals(expected, cleaner.clean(name), name)
            assertEquals(expected, cleaner.clean(expected), "Already clean: $name")
        }
    }

    @Test
    fun usesOnlySelectedRulesAndLeavesRawIdentityAndCustomNamesAlone() {
        val raw = ChannelEntity(
            channelId = "id", sourceId = "a", streamRef = "ref", title = "US| VIP - ESPN 4K",
            tvgId = "espn.us", tvgName = "ESPN HD", channelNumber = 42, heightPx = 2160,
        )
        val renamed = raw.copy(channelId = "user")
        val managed = raw.copy(channelId = "managed", sourceId = "dispatcharr")
        val rows = CatalogSortPolicy.filterAndSortVisible(
            listOf(raw, renamed, managed), emptySet(), emptyMap(),
            mapOf("user" to ChannelPrefEntity("user", customTitle = "My ESPN 4K")),
            sourceTypeBySourceId = mapOf("a" to SourceType.XTREAM.name, "dispatcharr" to SourceType.DISPATCHARR.name),
        ).first.associateBy { it.channelId }
        assertEquals(raw.copy(title = "ESPN"), rows["id"])
        assertEquals("My ESPN 4K", rows["user"]?.title)
        assertEquals(managed, rows["managed"])
        assertEquals("US| VIP - ESPN 4K", raw.title)
        assertEquals(raw.title, TitleOptimizer.cleanSingle(raw.title, TitleOptimizerConfig(enabled = false)))
        assertEquals("US| ESPN", TitleOptimizer.cleanSingle("US| ESPN HD", TitleOptimizerConfig(stripCountryPrefixes = false)))
        assertEquals("ESPN 4K", TitleOptimizer.cleanSingle(raw.title, TitleOptimizerConfig(words = listOf("VIP"))))
    }
}
