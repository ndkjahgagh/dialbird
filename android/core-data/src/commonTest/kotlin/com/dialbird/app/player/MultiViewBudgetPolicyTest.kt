package com.dialbird.app.player

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.ui.guide.ReplayGuideFilterPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiViewBudgetPolicyTest {

    @Test
    fun conflictingNetworksCanCoexistAndNeverSupplyEachOthersHdOrQualityOptions() {
        val abc = ch("abc", "one", "ABC KXYZ", "cs:KXYZ", heightPx = 2160)
        val cw = ch("cw", "two", "CW KXYZ", "cs:KXYZ")
        val hd = ch("abc-hd", "three", "ABC KXYZ HD", "cs:KXYZ", visibility = "standby")
        val sources = listOf(src("one"), src("two"), src("three")).associateBy { it.id }
        val selected = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = listOf(abc, cw), sourcesById = sources, maxTiles = 2, peerPool = listOf(hd),
            precomputedSportsIds = setOf("abc", "cw", "abc-hd"),
        )
        assertEquals(setOf("cw", "abc-hd"), selected.map { it.channelId }.toSet())
        val (options, _) = ChannelQualityPeerPolicy.buildLiveFeedOptions(
            abc, listOf(cw, hd), emptyList(), null, emptyMap(), emptyMap(), emptyMap(),
        ) { true }
        assertEquals(setOf("abc", "abc-hd"), options.map { it.channelId }.toSet())
    }

    private fun src(
        id: String,
        type: String = "XTREAM",
        maxConn: Int = 1,
        priority: Int = 1,
    ) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = type,
        classificationMode = "RAW_PROVIDER_SMART_FILTER",
        priority = priority,
        maxConnections = maxConn,
    )

    private fun ch(
        id: String,
        sourceId: String,
        title: String = id,
        canonicalKey: String = "",
        secondaryNetworkKey: String = "",
        bucket: String = "US Sports",
        visibility: String = "visible",
        heightPx: Int = 1080,
        fpsTier: Int = 2,
        hasCatchup: Boolean = false,
        callSign: String = "",
        network: String = "",
    ) = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "https://stream.example.invalid/$id.ts",
        title = title,
        rawGroup = bucket,
        bucket = bucket,
        visibility = visibility,
        canonicalKey = canonicalKey,
        secondaryNetworkKey = secondaryNetworkKey,
        heightPx = heightPx,
        fpsTier = fpsTier,
        hasCatchup = hasCatchup,
        callSign = callSign,
        network = network,
    )

    @Test
    fun groupAccountsNormalizesCaseWhitespaceAndIncludesXtreamFallbackBaseUrls() {
        val s1 = src("src_a", "XTREAM", maxConn = 1)
        val s2 = src("src_b", "XTREAM", maxConn = 1)
        val s3 = src("src_c", "STALKER", maxConn = 1)
        val s4 = src("src_d", "STALKER", maxConn = 1)
        val secrets = mapOf(
            "src_a" to SourceSecrets(
                xtreamBaseUrl = "https://PRIMARY.EXAMPLE.INVALID:8443",
                xtreamFallbackBaseUrls = listOf("https://FALLBACK2.EXAMPLE.INVALID:8443"),
                xtreamUsername = "  Alice  ",
            ),
            "src_b" to SourceSecrets(
                xtreamBaseUrl = "https://fallback2.example.invalid:8443",
                xtreamUsername = "alice",
            ),
            "src_c" to SourceSecrets(
                portalUrl = "https://PORTAL.EXAMPLE.INVALID/c/",
                portalMac = "  00:1a:79:aa:bb:cc  ",
            ),
            "src_d" to SourceSecrets(
                portalUrl = "https://portal.example.invalid/c/",
                portalMac = "00:1A:79:AA:BB:CC",
            ),
        )
        val grouped = MultiViewBudgetPolicy.groupAccounts(listOf(s1, s2, s3, s4)) { secrets.getValue(it) }
        assertEquals(grouped["src_a"], grouped["src_b"], "Sources sharing xtreamFallbackBaseUrls + case-insensitive user must share one account")
        assertEquals(grouped["src_c"], grouped["src_d"], "Stalker sources with mixed-case host/MAC must share one account")
        assertTrue(grouped["src_a"] != grouped["src_c"])
    }

    @Test
    fun onlyChecksPermissionsForMatchingFallbacksWhenAFeedNeedsOne() {
        val sources = listOf(src("a"), src("b")).associateBy { it.id }
        val requested = ch("requested", "a", canonicalKey = "espn")
        val unrelated = ch("other", "b", canonicalKey = "news")
        val blocked = ch("blocked", "b", canonicalKey = "espn")
        val allowed = ch("allowed", "b", canonicalKey = "espn")
        val checked = mutableListOf<String>()
        fun assign(reserved: Int) = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(requested),
            allEnabledChannels = listOf(unrelated, blocked, allowed),
            sourcesById = sources,
            maxTiles = 1,
            reservedByAccount = mapOf("a" to reserved),
            peerAllowed = {
                checked += it.channelId
                it != blocked
            },
        )
        assertEquals(listOf(requested), assign(0))
        assertTrue(checked.isEmpty())
        assertEquals(listOf(allowed), assign(1))
        assertEquals(listOf("blocked", "allowed"), checked)
    }

    @Test
    fun assignChannelsNormalizesReservedAccountsAndBlocksDuplicatePeerFallback() {
        val s1 = src("src_1", maxConn = 1)
        val s2 = src("src_2", maxConn = 2)
        val sourcesById = mapOf(s1.id to s1, s2.id to s2)
        val accountBySource = mapOf("src_1" to "acct_shared", "src_2" to "src_2")

        val espnS1 = ch("espn_1", "src_1", title = "ESPN HD", canonicalKey = "espn")
        val espnS2 = ch("espn_2", "src_2", title = "ESPN Backup", canonicalKey = "espn")
        val foxS2 = ch("fox_2", "src_2", title = "FS1 HD", canonicalKey = "fs1")

        // Requesting the same channelId twice must NOT fall through to peer espn_2 on tile 2.
        val deduped = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(espnS1, espnS1, foxS2),
            allEnabledChannels = listOf(espnS1, espnS2, foxS2),
            sourcesById = sourcesById,
            maxTiles = 3,
            accountBySource = accountBySource,
        )
        assertEquals(listOf("espn_1", "fox_2"), deduped.map { it.channelId })

        // Reserved account keyed by raw source ID ("src_1") normalizes to "acct_shared", blocking src_1 and triggering peer fallback to espn_2!
        val withReservation = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(espnS1, foxS2),
            allEnabledChannels = listOf(espnS1, espnS2, foxS2),
            sourcesById = sourcesById,
            maxTiles = 2,
            accountBySource = accountBySource,
            reservedByAccount = mapOf("src_1" to 1),
        )
        assertEquals(listOf("espn_2", "fox_2"), withReservation.map { it.channelId })
    }

    @Test
    fun pickAutoFillSportsHonorsReservationsEnabledSourcesPeerVisibilityAndUnifiedAdultFilter() {
        val enabled = src("src_en", maxConn = 2)
        val sourcesById = mapOf(enabled.id to enabled)

        val disabledShadow = ch("dis_espn", "src_disabled", title = "ESPN Disabled", canonicalKey = "espn")
        val enabledEspn = ch("en_espn", "src_en", title = "ESPN Enabled", canonicalKey = "espn")
        val enabledNfl = ch("en_nfl", "src_en", title = "NFL Network", canonicalKey = "nfl")
        val hiddenPeer = ch("hid_espn", "src_en", title = "ESPN Hidden", canonicalKey = "espn", visibility = "hidden_pool")
        val nsfwSports = ch("nsfw_sport", "src_en", title = "NSFW Boxing", canonicalKey = "nsfw_box", bucket = "NSFW Sports")
        val youthSports = ch("u18_sport", "src_en", title = "U18+ Youth Soccer", canonicalKey = "u18_soccer", bucket = "US Sports")

        assertFalse(MultiViewBudgetPolicy.isEligibleSports(nsfwSports))
        assertTrue(MultiViewBudgetPolicy.isEligibleSports(youthSports), "Youth U18+ sports must not be falsely flagged adult")

        // With 1 connection reserved (e.g. active DVR recording), max 1 of src_en's 2 connections remains;
        // disabled source channel must not shadow enabledEspn via seenCanonicalKeys!
        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = listOf(disabledShadow, enabledEspn, enabledNfl, nsfwSports, youthSports),
            sourcesById = sourcesById,
            maxTiles = 4,
            peerPool = listOf(hiddenPeer),
            reservedByAccount = mapOf("src_en" to 1),
        )
        assertEquals(1, picked.size)
        assertEquals("en_espn", picked.single().channelId)
    }

    @Test
    fun computeTileVideoCapNormalizesPipAndSideBySideHeroLayoutsAndUncapsWhenDisabled() {
        // Disabling smart scaling or single-tile mode returns uncapped Int.MAX_VALUE bounds (4K/60+ allowed).
        val disabled = MultiViewBudgetPolicy.computeTileVideoCap(
            layout = "2x2",
            tileIndex = 0,
            focusedTileIndex = 0,
            tileCount = 4,
            memoryTier = DeviceMemoryTier.LOW,
            smartScalingEnabled = false,
        )
        assertEquals(Int.MAX_VALUE, disabled.maxWidth)
        assertEquals(Int.MAX_VALUE, disabled.maxHeight)
        assertEquals(Int.MAX_VALUE, disabled.maxFrameRate)
        assertEquals(Int.MAX_VALUE, disabled.maxBitrateBps)

        val single = MultiViewBudgetPolicy.computeTileVideoCap(
            layout = "2-split",
            tileIndex = 0,
            focusedTileIndex = 0,
            tileCount = 1,
            memoryTier = DeviceMemoryTier.STANDARD,
            smartScalingEnabled = true,
        )
        assertEquals(Int.MAX_VALUE, single.maxHeight)

        // Hero primary tile in PiP / 1+1 / TWO_SIDE_BY_SIDE / 1+3 / 2-split gets full 1080p/20Mbps even on LOW/STANDARD tiers.
        for (layout in listOf("pip", "PICTURE_IN_PICTURE", "1+1", "TWO_SIDE_BY_SIDE", "2-SPLIT", "1+3")) {
            val heroCap = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = layout,
                tileIndex = 0,
                focusedTileIndex = 0,
                tileCount = 2,
                memoryTier = DeviceMemoryTier.STANDARD,
                smartScalingEnabled = true,
            )
            assertEquals(1080, heroCap.maxHeight, "Expected 1080p hero cap for layout=$layout")
            assertEquals(Int.MAX_VALUE, heroCap.maxBitrateBps, "Expected uncapped hero bitrate for layout=$layout")
        }
    }

    @Test
    fun playbackFeaturePoliciesAndReplayGuideFilterEnforceEndEpochQualityLabelsAndSafeMath() {
        // UpNextPlaybackPolicy: skips overlapping segment and handles Long.MAX_VALUE without overflow.
        val current = EpgProgramEntity(sourceId = "s", tvgIdLower = "c", startEpochSec = 1000L, endEpochSec = 2000L, title = "Show 1")
        val overlap = EpgProgramEntity(sourceId = "s", tvgIdLower = "c", startEpochSec = 1500L, endEpochSec = 2500L, title = "Overlap")
        val next = EpgProgramEntity(sourceId = "s", tvgIdLower = "c", startEpochSec = 2000L, endEpochSec = 3000L, title = "Show 2")
        val later = EpgProgramEntity(sourceId = "s", tvgIdLower = "c", startEpochSec = 3000L, endEpochSec = 4000L, title = "Show 3")
        val chosen = UpNextPlaybackPolicy.findNextCatchupProgram(
            channelPrograms = listOf(later, overlap, next),
            current = current,
            nowEpochSec = 5000L,
            isCatchupAvailable = { true },
        )
        assertEquals("Show 2", chosen?.title)
        assertNull(
            UpNextPlaybackPolicy.findNextCatchupProgram(
                channelPrograms = listOf(next),
                current = current.copy(startEpochSec = Long.MAX_VALUE - 10L, endEpochSec = Long.MAX_VALUE),
                nowEpochSec = Long.MAX_VALUE,
                isCatchupAvailable = { true },
            ),
        )

        // ChannelQualityPeerPolicy: ch.heightPx fallback, 480i/576i -> SD, accurate 50fps vs 60fps, callSign/network, higher-is-better fpsTier.
        assertEquals("SD", ChannelQualityPeerPolicy.inferQualityLabel("News 480i"))
        assertEquals("SD", ChannelQualityPeerPolicy.inferQualityLabel("Euro 576i"))
        assertEquals("FHD · 50fps", ChannelQualityPeerPolicy.inferQualityLabel("BBC One 1080p 50fps"))
        assertEquals("4K", ChannelQualityPeerPolicy.inferQualityLabel("Plain Title", channelHeightPx = 2160))

        val peer30 = ch("p30", "s1", title = "Sports A", heightPx = 1080, fpsTier = 1, callSign = "KSP", network = "ESPN")
        val peer60 = ch("p60", "s2", title = "Sports A", heightPx = 1080, fpsTier = 2, callSign = "KSP", network = "ESPN")
        val (opts, activeIdx) = ChannelQualityPeerPolicy.buildLiveFeedOptions(
            current = peer30,
            sameKeyPeers = listOf(peer60),
            sameTitlePeers = emptyList(),
            explicitBackup = null,
            sourceTypeBySourceId = mapOf("s1" to "M3U_PLAYLIST", "s2" to "M3U_PLAYLIST"),
            healthTiers = emptyMap(),
            verifiedStats = emptyMap(),
            allowsChannel = { true },
        )
        assertEquals(listOf("p60", "p30"), opts.map { it.channelId }, "Higher fpsTier (2) must rank above lower fpsTier (1)")
        assertEquals(1, activeIdx)
        assertEquals("KSP", opts.first().callSign)
        assertEquals("ESPN", opts.first().network)

        // ReplayGuideFilterPolicy: deduplicates channelId and computes overflow-safe step offsets.
        val dupCh = ch("rep1", "s1", hasCatchup = true)
        val filtered = ReplayGuideFilterPolicy.filterCatchupChannelsAndPrograms(
            channels = listOf(dupCh, dupCh),
            programsByChannelId = mapOf("rep1" to listOf(current)),
            nowEpochSec = 5000L,
            isCatchupAvailable = { _, _, _ -> true },
        )
        assertEquals(1, filtered.channels.size)
        assertNotNull(filtered.programsByChannelId["rep1"])
        assertEquals(48, ReplayGuideFilterPolicy.computeRestoreStepOffset(Long.MAX_VALUE, 0L, -48, 48))
        assertEquals(-48, ReplayGuideFilterPolicy.computeRestoreStepOffset(Long.MIN_VALUE, 0L, -48, 48))
        // Inverted minStep/maxStep does not throw IllegalArgumentException.
        assertEquals(-10, ReplayGuideFilterPolicy.computeRestoreStepOffset(0L, 100_000L, 10, -10))
    }
}
