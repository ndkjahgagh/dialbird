package com.dialbird.app

import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GuideSummaryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupCacheAndBackgroundSyncTest {

    private fun sampleChannel(
        id: String,
        bucket: String = "US Sports",
        sourceId: String = "src_1",
        tvgIdLower: String = id,
    ): ChannelEntity = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "https://secretuser:secretpass@provider.example/live/$id.ts",
        tvgId = id.uppercase(),
        tvgIdLower = tvgIdLower,
        tvgName = "Channel $id",
        title = "Channel $id",
        rawGroup = bucket,
        bucket = bucket,
        visibility = "visible",
        logoUrl = "https://cdn.example/logos/$id.png",
        catchupSource = "https://secretuser:secretpass@provider.example/timeshift/$id",
        streamUserAgent = "SecretCustomUA/9.9",
        streamReferer = "https://secret.referer.example/token=abc123",
    )

    @Test
    fun startupCacheStripsAllSecretsPrioritizesFavsAndRecentsAndPrunesExpiredEpg() {
        val now = 1_750_000_000L
        val source = PlaylistSourceEntity(
            id = "src_1",
            name = "Primary IPTV",
            sourceType = "XTREAM",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            enabled = true,
            lastSyncEpochSec = now - 60L,
            lastSyncChannelCount = 2_800,
        )
        val channels = (1..2_800).map { idx -> sampleChannel("ch_$idx") }
        val favIds = listOf("ch_2795", "ch_2796")
        val recentIds = listOf("ch_2799", "ch_2800")
        val epgMap = mapOf(
            "ch_2795" to listOf(
                EpgProgramEntity(
                    sourceId = "src_1",
                    tvgIdLower = "ch_2795",
                    startEpochSec = now - 7200L,
                    endEpochSec = now - 3600L, // expired
                    title = "Old Show",
                ),
                EpgProgramEntity(
                    sourceId = "src_1",
                    tvgIdLower = "ch_2795",
                    startEpochSec = now - 600L,
                    endEpochSec = now + 3000L, // active
                    title = "Live Championship",
                ),
            ),
        )

        val snapshot = StartupCatalogCache.buildSnapshot(
            sources = listOf(source),
            visibleChannels = channels,
            buckets = listOf("US Sports"),
            favoriteOrderIds = favIds,
            recentChannelIds = recentIds,
            epgByChannelId = epgMap,
            nowEpochSec = now,
        )
        val encoded = StartupCatalogCache.encode(snapshot)
        assertTrue("Encoded snapshot must explicitly include schema version", encoded.contains("\"version\":1"))
        assertNull("Snapshot missing explicit version must fail decode", StartupCatalogCache.decode(encoded.replace("\"version\":1,", "")))
        assertFalse("Startup cache must never contain credentials", encoded.contains("secretuser"))
        assertFalse("Startup cache must never contain passwords", encoded.contains("secretpass"))
        assertFalse("Startup cache must never contain stream URLs", encoded.contains("provider.example/live"))
        assertFalse("Startup cache must never contain catchup URLs", encoded.contains("timeshift"))
        assertFalse("Startup cache must never contain stream referer", encoded.contains("secret.referer.example"))
        assertFalse("Startup cache must never contain custom UA", encoded.contains("SecretCustomUA"))

        val decoded = StartupCatalogCache.decode(encoded)
        assertNotNull(decoded)
        decoded!!
        assertEquals(StartupCatalogCache.MAX_CACHED_CHANNELS, decoded.channels.size)
        assertEquals(2_800, decoded.totalVisibleCount)

        val cachedIds = decoded.channels.map { it.channelId }.toSet()
        assertTrue("Favorites at tail of large catalog must be prioritized", "ch_2795" in cachedIds)
        assertTrue("Favorites at tail of large catalog must be prioritized", "ch_2796" in cachedIds)
        assertTrue("Recents at tail of large catalog must be prioritized", "ch_2799" in cachedIds)
        assertTrue("Recents at tail of large catalog must be prioritized", "ch_2800" in cachedIds)

        val hydratedChannels = StartupCatalogCache.toChannelEntities(decoded)
        assertEquals(StartupCatalogCache.MAX_CACHED_CHANNELS, hydratedChannels.size)
        assertTrue(hydratedChannels.all { it.streamRef.isEmpty() && it.catchupSource.isEmpty() && it.streamReferer.isEmpty() })

        val hydratedEpg = StartupCatalogCache.toEpgSummaryMap(decoded, nowEpochSec = now)
        val favProgs = hydratedEpg["ch_2795"].orEmpty()
        assertEquals(1, favProgs.size)
        assertEquals("Live Championship", favProgs.first().title)
    }

    @Test
    fun startupCacheHydrationRespectsParentalGate() {
        val now = 1_750_000_000L
        val channels = listOf(
            sampleChannel("c_sports", bucket = "US Sports"),
            sampleChannel("c_movies", bucket = "US Movies"),
        )
        val snapshot = StartupCatalogCache.buildSnapshot(
            sources = emptyList(),
            visibleChannels = channels,
            buckets = listOf("US Sports", "US Movies"),
            favoriteOrderIds = emptyList(),
            recentChannelIds = emptyList(),
            nowEpochSec = now,
        )
        val restrictedRules = ParentRules(
            enabled = true,
            unlocked = false,
            groups = setOf("US Movies"),
        )
        val hydrated = StartupCatalogCache.toChannelEntities(snapshot, parentRules = restrictedRules)
        assertEquals(listOf("c_sports"), hydrated.map { it.channelId })
    }

    @Test
    fun backgroundSyncPolicyClampingAndScopeParsing() {
        assertEquals(2, BackgroundSyncPolicy.clampIntervalHours(0))
        assertEquals(2, BackgroundSyncPolicy.clampIntervalHours(1))
        assertEquals(2, BackgroundSyncPolicy.clampIntervalHours(2))
        assertTrue(BackgroundSyncPolicy.clampIntervalHours(3) in BackgroundSyncPolicy.INTERVAL_OPTIONS_HOURS)
        assertEquals(4, BackgroundSyncPolicy.clampIntervalHours(4))
        assertTrue(BackgroundSyncPolicy.clampIntervalHours(9) in BackgroundSyncPolicy.INTERVAL_OPTIONS_HOURS)
        assertEquals(12, BackgroundSyncPolicy.clampIntervalHours(12))
        assertEquals(24, BackgroundSyncPolicy.clampIntervalHours(48))

        assertEquals(BackgroundSyncScope.FULL_CATALOG_AND_EPG, BackgroundSyncScope.fromString(null))
        assertEquals(BackgroundSyncScope.FULL_CATALOG_AND_EPG, BackgroundSyncScope.fromString("UNKNOWN"))
        assertEquals(BackgroundSyncScope.EPG_ONLY, BackgroundSyncScope.fromString("EPG_ONLY"))
        assertEquals(BackgroundSyncScope.EPG_ONLY, BackgroundSyncScope.fromString("epg_only"))
    }

    @Test
    fun backupCodecRoundTripsBackgroundSyncStartupCacheAndAlignedDefaults() {
        val defaults = BackupPlaybackSettings()
        assertTrue(defaults.showUnhealthyFeeds)
        assertFalse(defaults.previewInGuide)
        assertTrue(defaults.bgSyncEnabled)
        assertEquals(BackgroundSyncScope.FULL_CATALOG_AND_EPG.name, defaults.bgSyncScope)
        assertTrue(defaults.syncOnLaunch)
        assertTrue(defaults.startupCatalogCacheEnabled)

        val customSettings = BackupPlaybackSettings(
            epgRefreshIntervalHours = 4,
            bgSyncEnabled = false,
            bgSyncScope = BackgroundSyncScope.EPG_ONLY.name,
            syncOnLaunch = false,
            startupCatalogCacheEnabled = false,
            syncOnMetered = true,
        )
        val emptySecrets = object : SourceSecretProvider {
            override fun getSecrets(sourceId: String): SourceSecrets = SourceSecrets()
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
            override fun deleteSecrets(sourceId: String) = Unit
            override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
        }
        val exported = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = emptySecrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = customSettings,
            includeCredentials = false,
        )
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals(4, decoded.settings.epgRefreshIntervalHours)
        assertFalse(decoded.settings.bgSyncEnabled)
        assertEquals(BackgroundSyncScope.EPG_ONLY.name, decoded.settings.bgSyncScope)
        assertFalse(decoded.settings.syncOnLaunch)
        assertFalse(decoded.settings.startupCatalogCacheEnabled)
        assertTrue(decoded.settings.syncOnMetered)
    }

    @Test
    fun guideSummaryCacheSkipsUnchangedRefreshAndAppliesOffsetsInBuildSummaryMap() {
        val now = 1_750_000_000L
        val ch = sampleChannel("c1", sourceId = "s1", tvgIdLower = "espn.us")
        val progNow = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "espn.us",
            startEpochSec = now - 600L,
            endEpochSec = now + 1800L,
            title = "SportsCenter",
        )
        val progNext = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "espn.us",
            startEpochSec = now + 1800L,
            endEpochSec = now + 5400L,
            title = "NBA Tonight",
        )
        val cache = GuideSummaryCache(listOf(ch))
        val first = cache.refresh(now) { _, _, _ -> mapOf("c1" to listOf(progNow, progNext)) }
        assertNotNull(first)
        assertEquals(listOf("SportsCenter", "NBA Tonight"), first!!["c1"]?.map { it.title })

        // Re-running before next boundary returns null (no redundant UI update).
        val unchanged = cache.refresh(now + 10L) { _, _, _ -> mapOf("c1" to listOf(progNow, progNext)) }
        assertNull(unchanged)

        // Static summary builder applies source + channel EPG offset minutes.
        val source = PlaylistSourceEntity(
            id = "s1",
            name = "Test",
            sourceType = "M3U_PLAYLIST",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            epgOffsetMinutes = 60,
        )
        val shiftedRaw = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "espn.us",
            startEpochSec = now - 4200L,
            endEpochSec = now - 1800L, // Becomes now - 600 .. now + 1800 after +60m offset!
            title = "Shifted Live Show",
        )
        val built = GuideSummaryCache.buildSummaryMap(
            channels = listOf(ch),
            programs = listOf(shiftedRaw),
            channelPrefs = mapOf("c1" to ChannelPrefEntity(channelId = "c1")),
            sourcesById = mapOf("s1" to source),
            nowEpochSec = now,
        )
        assertEquals(listOf("Shifted Live Show"), built["c1"]?.map { it.title })

        // Chained source + channel offsets via withAdditionalDisplayOffset must accumulate, never overwrite
        val stacked = shiftedRaw.withDisplayOffset(60).withAdditionalDisplayOffset(30)
        assertEquals(shiftedRaw.startEpochSec + 90L * 60L, stacked.startEpochSec)
        assertEquals(shiftedRaw.endEpochSec + 90L * 60L, stacked.endEpochSec)
        assertEquals(shiftedRaw.startEpochSec, stacked.providerStartEpochSec())
    }

    @Test
    fun feedHealthStorePrunesExpiredRecords() {
        val store = FeedHealthStore()
        val t0 = 10_000L
        store.recordFailure("ch_dead", "Dead Channel", nowMs = t0)
        assertTrue("ch_dead" in store.unhealthyChannelIds(nowMs = t0 + 1_000L))
        // After cooldown elapses, record is pruned cleanly.
        assertTrue(store.unhealthyChannelIds(nowMs = t0 + 30L * 60_000L).isEmpty())
    }
}
