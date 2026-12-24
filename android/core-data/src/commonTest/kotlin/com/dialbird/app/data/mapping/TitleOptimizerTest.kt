package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SourceType
import kotlin.test.Test
import kotlin.test.assertEquals

class TitleOptimizerTest {
    @Test
    fun asciiCustomWordAllowsUnicodeCaseEquivalentInTitle() {
        val cleaner = TitleOptimizer.compile(TitleOptimizerConfig(words = listOf("izmir")))
        assertEquals("News", cleaner.clean("İzmir News"))
        assertEquals("News", cleaner.clean("Izmir News"))
        assertEquals("İzmirli News", cleaner.clean("İzmirli News"))
    }

    @Test
    fun customizingWordsKeepsStationAndProgramNames() {
        val tags = TitleOptimizer.DEFAULT_WORDS + "SampleProvider"
        val custom = TitleOptimizer.compile(TitleOptimizerConfig(words = tags))
        val withoutHd = TitleOptimizer.compile(TitleOptimizerConfig(words = tags - "HD"))
        val defaults = TitleOptimizer.compile(TitleOptimizerConfig())
        for (title in listOf("GB News", "BR Fernsehen Süd", "CN Cartoon Network", "WWE Raw", "WWE Monday Night Raw", "Mirror Now", "Black Mirror")) {
            assertEquals(title, defaults.clean("$title HD"))
            assertEquals(title, custom.clean("SampleProvider $title HD"))
            assertEquals("$title HD", withoutHd.clean("SampleProvider $title HD"))
        }
        assertEquals("ESPN", custom.clean("PRIME: ESPN RAW [Mirror] SampleProvider"))
        assertEquals("ESPN", defaults.clean("RAW ESPN"))
        val spacedOnly = TitleOptimizer.compile(TitleOptimizerConfig(words = listOf("60 FPS")))
        assertEquals("ESPN 60FPS", spacedOnly.clean("ESPN 60FPS 60 FPS"))
    }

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
    fun removesDecoratedProviderFieldsAndKeepsActualStationNames() {
        val cleaner = TitleOptimizer.compile(TitleOptimizerConfig())
        val cases = mapOf(
            "PRIME: BBC NEWS ᴿᴬᵂ" to "BBC NEWS",
            "GOLD: 6ABC Philadelphia RAW" to "6ABC Philadelphia",
            "PREM: Planet TV ⱽIP RAW ◉" to "Planet TV",
            "TV: ESPN ⱽᴵᴾ ᵁᴴᴰ ³⁸⁴⁰ᴾ" to "ESPN",
            "|US| ESPN ᴴᴰ" to "ESPN",
            "|NEWS|BBC World News HD" to "BBC World News",
            "CA-F | NAT GEO" to "NAT GEO",
            "US-P| FOX 2 (KTVU) San Francisco FHD" to "FOX 2 (KTVU) San Francisco",
            "IN-NEWS | News 24 HD" to "News 24",
            "(MX) (IZ) Canal 6 (Puebla) HD" to "Canal 6 (Puebla)",
            "(FR) (M) BFM Marseille Provence" to "BFM Marseille Provence",
            "BR: ESPN 2 FHD | SampleTV Premium" to "ESPN 2",
            "RU | TV1000 PREMIUM HD" to "TV1000 PREMIUM",
            "|RU| Amedia Premium" to "Amedia Premium",
            "CA (FR) RDS SD" to "RDS",
            "AR | UAE | Abu Dhabi Sports 1" to "Abu Dhabi Sports 1",
            "CA FR: RDS HD" to "RDS",
            "PK: UK 44" to "UK 44",
            "|DE|BR Fernsehen Süd" to "BR Fernsehen Süd",
            "US Open Tennis HD" to "US Open Tennis",
            "USA Network FHD" to "USA Network",
            "UK: GB NEWS 4K ◉" to "GB NEWS",
            "IN-NEWS | Mirror Now" to "Mirror Now",
            "US: Black Mirror RAW" to "Black Mirror",
            "US: ESPN [Mirror] FHD" to "ESPN",
            "|NO| Viasat Nature FHD Multi-Sub" to "Viasat Nature",
            "|MX| DE PELICULA PLUS" to "DE PELICULA PLUS",
            "DE: DAZN 1 HD LQ" to "DAZN 1",
            "IR: BBC Persian F HD" to "BBC Persian",
            "VIP PT | AR TV" to "AR TV",
            "FR | Culture |-4H|" to "Culture -4H",
            "FR | Culture +1" to "Culture +1",
            "ABC: Austin TX KVUE" to "ABC: Austin TX KVUE",
            "ESPN Premium" to "ESPN Premium",
            "Prime Video" to "Prime Video",
            "GOLD TV HD" to "GOLD TV",
            "France 2 (W)" to "France 2 (W)",
            "FOX 5 (WNYW) New York HD" to "FOX 5 (WNYW) New York",
        )
        for ((name, expected) in cases) {
            assertEquals(expected, cleaner.clean(name), name)
            assertEquals(expected, cleaner.clean(expected), "Already clean: $name")
        }
        val keepCountries = TitleOptimizer.compile(TitleOptimizerConfig(stripCountryPrefixes = false))
        assertEquals("US-P| ESPN", keepCountries.clean("US-P| ESPN ᴴᴰ"))
        val custom = TitleOptimizer.compile(TitleOptimizerConfig(words = listOf("HD")))
        assertEquals("PRIME: ESPN LQ", custom.clean("PRIME: ESPN LQ HD"))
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
            sourcePriorityById = emptyMap(),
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
