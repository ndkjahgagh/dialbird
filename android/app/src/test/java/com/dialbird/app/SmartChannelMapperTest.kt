package com.dialbird.app

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.UserMarketPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartChannelMapperTest {

    private fun curatedM3uSource(id: String = "src_m3u", priority: Int = 0) = PlaylistSourceEntity(
        id = id,
        name = "Curated Playlist",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        priority = priority,
        maxConnections = 2,
        includeUnmatchedGroups = true,
        enabled = true,
    )

    private fun rawXtreamSource(id: String = "src_xt", priority: Int = 10, includeUnmatched: Boolean = false) =
        PlaylistSourceEntity(
            id = id,
            name = "Raw IPTV",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            priority = priority,
            maxConnections = 1,
            includeUnmatchedGroups = includeUnmatched,
            enabled = true,
        )

    private fun sampleMarketPrefs(): UserMarketPrefs {
        val metros = listOf(
            MetroRegionConfig(
                key = "DALLAS",
                displayName = "Dallas / Fort Worth",
                region = "South",
                cities = listOf("DALLAS", "FORT WORTH"),
                callSigns = mapOf("ABC" to listOf("WFAA"), "FOX" to listOf("KDFW")),
            ),
            MetroRegionConfig(
                key = "AUSTIN",
                displayName = "Austin",
                region = "South",
                cities = listOf("AUSTIN"),
                callSigns = mapOf("FOX" to listOf("KTBC")),
            ),
            MetroRegionConfig(
                key = "CHICAGO",
                displayName = "Chicago",
                region = "Midwest",
                cities = listOf("CHICAGO"),
                callSigns = mapOf("ABC" to listOf("WLS")),
            ),
        )
        return UserMarketPrefs(
            primaryMetroKeys = setOf("DALLAS"),
            regionalMetroKeys = setOf("AUSTIN"),
            enabledRegions = setOf("South"),
            allMetros = metros,
        )
    }

    @Test
    fun curatedPassthroughPreservesGroupsAndChannelNumbers() {
        val src = curatedM3uSource()
        val candidates = listOf(
            MappedChannelCandidate(
                streamRef = "https://iptv.example.com/ch/wfaa",
                tvgId = "WFAA.us",
                tvgName = "WFAA ABC 8",
                title = "WFAA ABC 8 Dallas",
                rawGroup = "Local News & ABC",
                channelNumber = 8,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "https://iptv.example.com/ch/espn",
                tvgId = "ESPN.us",
                tvgName = "ESPN",
                title = "ESPN HD 60fps",
                rawGroup = "Sports Favorites",
                channelNumber = 206,
                logoUrl = "",
            ),
        )

        val entities = SmartChannelMapper.buildChannelEntitiesForSource(
            source = src,
            candidates = candidates,
            nowEpochSec = 1_750_000_000L,
            marketPrefs = sampleMarketPrefs(),
        )
        assertEquals(2, entities.size)
        assertEquals("visible", entities[0].visibility)
        assertEquals("Local News & ABC", entities[0].bucket)
        assertEquals(8, entities[0].channelNumber)
        assertEquals("WFAA", entities[0].callSign)

        assertEquals("visible", entities[1].visibility)
        assertEquals("Sports Favorites", entities[1].bucket)
        assertEquals(206, entities[1].channelNumber)
        assertEquals("ESPN", entities[1].network)
    }

    @Test
    fun rawProviderSmartFilterMapsDynamicUserMarketsSportsAndEntertainmentProperly() {
        val src = rawXtreamSource()
        val candidates = listOf(
            MappedChannelCandidate(
                streamRef = "xtream:live:101.ts",
                tvgId = "kdfw.us",
                tvgName = "US| FOX (KDFW) DALLAS",
                title = "US| FOX (KDFW) DALLAS FHD 60FPS",
                rawGroup = "US| FOX NETWORK",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:102.ts",
                tvgId = "ktbc.us",
                tvgName = "US| FOX (KTBC) AUSTIN",
                title = "US| FOX (KTBC) AUSTIN HD",
                rawGroup = "US| FOX NETWORK",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:103.ts",
                tvgId = "wls.us",
                tvgName = "US| ABC (WLS) CHICAGO",
                title = "US| ABC (WLS) CHICAGO HD",
                rawGroup = "US| ABC NETWORK",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:104.ts",
                tvgId = "espn.us",
                tvgName = "US: ESPN HD 60FPS",
                title = "US| ESPN ᴿᴬᵂ 60FPS",
                rawGroup = "US| SPORTS NETWORK",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:105.ts",
                tvgId = "nfl1.us",
                tvgName = "DALLAS COWBOYS 01",
                title = "NFL: DALLAS COWBOYS LIVE 01",
                rawGroup = "US| NFL TEAMS",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:106.ts",
                tvgId = "filmrise.us",
                tvgName = "US| FILMRISE ACTION",
                title = "US| FILMRISE ACTION HD",
                rawGroup = "US| ENTERTAINMENT",
                channelNumber = null,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:107.ts",
                tvgId = "",
                tvgName = "FR| TF1 HD",
                title = "FR| TF1 HD",
                rawGroup = "FR| GENERAL",
                channelNumber = null,
                logoUrl = "",
            ),
        )

        val entities = SmartChannelMapper.buildChannelEntitiesForSource(
            source = src,
            candidates = candidates,
            nowEpochSec = 1_750_000_000L,
            marketPrefs = sampleMarketPrefs(),
        )
        val byTitle = entities.associateBy { it.streamRef }

        val foxDallas = byTitle["xtream:live:101.ts"]!!
        assertEquals("visible", foxDallas.visibility)
        assertEquals("Local TV", foxDallas.bucket)
        assertEquals("KDFW", foxDallas.callSign)
        assertEquals("FOX", foxDallas.network)

        val foxAustin = byTitle["xtream:live:102.ts"]!!
        assertEquals("visible", foxAustin.visibility)
        assertEquals("Regional TV", foxAustin.bucket)

        // When user has selected home/regional markets, out-of-market affiliates stay in Hidden US Affiliates
        val abcChicago = byTitle["xtream:live:103.ts"]!!
        assertEquals("hidden_pool", abcChicago.visibility)
        assertEquals("Hidden US Affiliates", abcChicago.bucket)

        // Without selected markets, recognizable US local affiliates remain visible under US Local TV
        val noMarketEntities = SmartChannelMapper.buildChannelEntitiesForSource(
            source = src,
            candidates = listOf(candidates[2]),
            nowEpochSec = 1_750_000_000L,
            marketPrefs = UserMarketPrefs(),
        )
        assertEquals("visible", noMarketEntities[0].visibility)
        assertEquals("US Local TV", noMarketEntities[0].bucket)

        val espn = byTitle["xtream:live:104.ts"]!!
        assertEquals("visible", espn.visibility)
        assertEquals("US Sports", espn.bucket)
        assertEquals("ESPN", espn.network)
        assertEquals(2, espn.fpsTier)

        val cowboys = byTitle["xtream:live:105.ts"]!!
        assertEquals("hidden_pool", cowboys.visibility)
        assertEquals("Hidden US Team Feeds", cowboys.bucket)

        // FilmRise contains "FS1"? No, it shouldn't false-match FS/Sports either
        val filmrise = byTitle["xtream:live:106.ts"]!!
        assertEquals("visible", filmrise.visibility)
        assertEquals("US Entertainment", filmrise.bucket)

        // Foreign unmatched group is dropped when includeUnmatchedGroups = false
        assertFalse(byTitle.containsKey("xtream:live:107.ts"))
    }

    @Test
    fun crossSourceDeduplicationLinksPeersResetsOrphanedStandbyAndComputesDiffs() {
        val m3uSrc = curatedM3uSource(id = "src_m3u", priority = 0)
        val xtSrc = rawXtreamSource(id = "src_xt", priority = 10)
        val sourcesById = mapOf(m3uSrc.id to m3uSrc, xtSrc.id to xtSrc)

        val m3uList = SmartChannelMapper.buildChannelEntitiesForSource(
            m3uSrc,
            listOf(
                MappedChannelCandidate(
                    streamRef = "https://iptv.example.com/ch/espn",
                    tvgId = "ESPN.us",
                    tvgName = "ESPN",
                    title = "ESPN",
                    rawGroup = "Sports",
                    channelNumber = 206,
                    logoUrl = "",
                )
            ),
            nowEpochSec = 1_750_000_000L,
        )
        val xtList = SmartChannelMapper.buildChannelEntitiesForSource(
            xtSrc,
            listOf(
                MappedChannelCandidate(
                    streamRef = "xtream:live:555.ts",
                    tvgId = "espn.us",
                    tvgName = "ESPN",
                    title = "US| ESPN 60FPS",
                    rawGroup = "US| SPORTS NETWORK",
                    channelNumber = null,
                    logoUrl = "",
                )
            ),
            nowEpochSec = 1_750_000_000L,
        )

        val combined = m3uList + xtList
        val diffs = SmartChannelMapper.computeDeduplicationDiffs(combined, sourcesById)
        assertEquals(1, diffs.size)
        assertEquals("standby", diffs[0].visibility)
        assertEquals("src_xt", diffs[0].sourceId)

        val deduped = SmartChannelMapper.deduplicateAcrossSources(combined, sourcesById)
        val primaryEspn = deduped.first { it.sourceId == "src_m3u" }
        val standbyEspn = deduped.first { it.sourceId == "src_xt" }

        assertEquals("visible", primaryEspn.visibility)
        assertEquals("standby", standbyEspn.visibility)
        assertEquals(primaryEspn.canonicalKey, standbyEspn.canonicalKey)

        // When primary source is disabled/removed, deduplication promotes standby back to visible
        val xtOnlyDiffs = SmartChannelMapper.computeDeduplicationDiffs(
            listOf(standbyEspn),
            mapOf(xtSrc.id to xtSrc),
        )
        assertEquals(1, xtOnlyDiffs.size)
        assertEquals("visible", xtOnlyDiffs[0].visibility)

        val peers = SmartChannelMapper.selectFailoverPeers(
            target = primaryEspn,
            candidates = deduped,
            sourcesById = sourcesById,
        )
        assertEquals(1, peers.size)
        assertEquals(standbyEspn.channelId, peers[0].channelId)
        assertTrue(peers[0].streamRef.startsWith("xtream:live:"))
    }

    @Test
    fun metroBoundaryMatchingDoesNotFalseMatchAtlantaDallasBroadcastAndReclassifyUpdatesSortOrder() {
        val laAndDcPrefs = UserMarketPrefs(
            primaryMetroKeys = setOf("LOS_ANGELES", "WASHINGTON"),
            regionalMetroKeys = emptySet(),
            enabledRegions = emptySet(),
            allMetros = listOf(
                MetroRegionConfig(
                    key = "LOS_ANGELES",
                    displayName = "Los Angeles",
                    region = "West",
                    cities = listOf("LOS ANGELES", "LA", "ANAHEIM"),
                    callSigns = mapOf("FOX" to listOf("KTTV")),
                ),
                MetroRegionConfig(
                    key = "WASHINGTON",
                    displayName = "Washington DC",
                    region = "Northeast",
                    cities = listOf("WASHINGTON", "DC"),
                    callSigns = mapOf("CBS" to listOf("WUSA")),
                ),
            ),
        )
        val dallasPrefs = sampleMarketPrefs()
        val rawSrc = rawXtreamSource(id = "src_loc")
        val cands = listOf(
            MappedChannelCandidate(
                streamRef = "xtream:live:1.ts",
                tvgId = "",
                tvgName = "FOX 5 Atlanta",
                title = "US| FOX 5 ATLANTA BROADCAST",
                rawGroup = "US | Locals",
                channelNumber = 5,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:2.ts",
                tvgId = "",
                tvgName = "ABC 8 Dallas",
                title = "US| WFAA ABC 8 DALLAS",
                rawGroup = "US | Locals",
                channelNumber = 8,
                logoUrl = "",
            ),
            MappedChannelCandidate(
                streamRef = "xtream:live:3.ts",
                tvgId = "",
                tvgName = "FOX 4K",
                title = "US| FOX 4K UHD",
                rawGroup = "US| 4K UHD",
                channelNumber = 219,
                logoUrl = "",
            ),
        )
        val builtLa = SmartChannelMapper.buildChannelEntitiesForSource(rawSrc, cands, 1_750_000_000L, laAndDcPrefs)
        assertEquals(3, builtLa.size)
        // "LA" / "DC" must NOT substring-match "ATLANTA", "DALLAS", or "BROADCAST"
        assertEquals("hidden_pool", builtLa[0].visibility)
        assertEquals("hidden_pool", builtLa[1].visibility)
        assertEquals("US Sports", builtLa[2].bucket)
        assertEquals(2160, builtLa[2].heightPx)

        // Switching market prefs to Dallas promotes WFAA and updates sortOrder & canonicalKey in place
        val reclassified = SmartChannelMapper.reclassifyExistingChannels(rawSrc, builtLa, dallasPrefs)
        val newWfaa = reclassified.first { it.streamRef == "xtream:live:2.ts" }
        assertEquals("visible", newWfaa.visibility)
        assertEquals("Local TV", newWfaa.bucket)
        assertTrue(newWfaa.sortOrder < builtLa[1].sortOrder)
    }
}
