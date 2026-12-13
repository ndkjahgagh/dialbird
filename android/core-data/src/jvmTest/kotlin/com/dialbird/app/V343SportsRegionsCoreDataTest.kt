package com.dialbird.app

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D-02 / D-31 / D-48: market classification must not hide every US affiliate when selections do not resolve to
 * a known metro, must match Android's unconfigured classification once the real bundle is loaded, and the
 * sports config loader must never throw or fail silently.
 */
class V343SportsRegionsCoreDataTest {

    private val loader = SportsConfigLoader()

    @BeforeTest
    fun resetCache() = SportsConfigLoader.resetSharedCacheForTests()

    @AfterTest
    fun resetCacheAfter() = SportsConfigLoader.resetSharedCacheForTests()

    private fun realBundle(): SportsConfigBundle {
        val file = File("../app/src/main/assets/${SportsConfigLoader.BUNDLED_CONFIG_FILE_NAME}")
        assertTrue(file.isFile, "missing ${file.absolutePath}")
        return loader.decodeConfigBundle(file.readText(Charsets.UTF_8))
    }

    private fun classify(group: String, title: String, prefs: UserMarketPrefs) =
        SmartChannelMapper.classifyChannelGroup(
            mode = ClassificationMode.RAW_PROVIDER_SMART_FILTER,
            includeUnmatchedGroups = false,
            groupTitle = group,
            title = title,
            tvgName = "",
            marketMatcher = SmartChannelMapper.compileMarketMatcher(prefs),
        )

    @Test
    fun selectedMetroUnknownToThisInstallFallsBackToUnconfiguredClassification() {
        // A backup restored on an install without metros (or with a stale metro key) used to mark markets as
        // "configured" with no call signs, hiding every affiliate in "Hidden US Affiliates".
        val noMetros = UserMarketPrefs(primaryMetroKeys = setOf("BOSTON"), enabledRegions = setOf("Northeast"), allMetros = emptyList())
        assertEquals("visible" to "US Local TV", classify("US | CBS", "WBZ CBS Boston", noMetros).let { it.visibility to it.bucket })

        val staleKey = UserMarketPrefs(primaryMetroKeys = setOf("NOT_A_METRO"), allMetros = realBundle().regions)
        assertEquals("visible" to "US Local TV", classify("US | CBS", "WBZ CBS Boston", staleKey).let { it.visibility to it.bucket })
    }

    @Test
    fun knownSelectedMetroStillClassifiesAsLocalAndHidesOtherMarkets() {
        val prefs = UserMarketPrefs(primaryMetroKeys = setOf("BOSTON"), allMetros = realBundle().regions)
        assertEquals("visible" to "Local TV", classify("US | CBS", "WBZ CBS Boston", prefs).let { it.visibility to it.bucket })
        assertEquals("hidden_pool", classify("US | CBS", "WBBM CBS Chicago", prefs).visibility)
    }

    @Test
    fun cityNamedAffiliateWithoutCallSignMatchesAndroidWhenNoMarketIsSelected() {
        val prefs = UserMarketPrefs(allMetros = realBundle().regions)
        assertEquals("visible" to "US Local TV", classify("US | NBC", "NBC Boston", prefs).let { it.visibility to it.bucket })
        assertEquals("visible" to "US Local TV", classify("US | CBS", "CBS Chicago", prefs).let { it.visibility to it.bucket })
    }

    @Test
    fun throwingProviderReturnsEmptyBundleAndReportsOnce() {
        val reported = ArrayList<Throwable>()
        val throwing = SportsConfigLoader(
            rawConfigProvider = { throw IOException("asset missing") },
            onDecodeFailure = { reported += it },
        )
        assertEquals(SportsConfigBundle(), throwing.loadBundledConfig())
        assertEquals(SportsConfigBundle(), throwing.loadBundledConfig())
        assertEquals(1, reported.size)
        assertTrue(reported.single() is IOException)
    }

    @Test
    fun missingProviderBlankPayloadAndUndecodablePayloadAreReported() {
        for (provider in listOf<(() -> String?)?>(null, { null }, { "  " }, { "{not json" }, { "{}" })) {
            val reported = ArrayList<Throwable>()
            val l = SportsConfigLoader(rawConfigProvider = provider, onDecodeFailure = { reported += it })
            val bundle = l.loadBundledConfig()
            assertTrue(bundle.regions.isEmpty() && bundle.scoreboards.isEmpty())
            assertEquals(1, reported.size, "provider case must be reported exactly once")
        }
    }

    @Test
    fun realBundleLoadsThroughProviderAndIsCached() {
        val raw = File("../app/src/main/assets/${SportsConfigLoader.BUNDLED_CONFIG_FILE_NAME}").readText(Charsets.UTF_8)
        var calls = 0
        val reported = ArrayList<Throwable>()
        val l = SportsConfigLoader(rawConfigProvider = { calls++; raw }, onDecodeFailure = { reported += it })
        val bundle = l.loadBundledConfig()
        assertEquals(49, bundle.regions.size)
        assertEquals(13, bundle.scoreboards.size)
        assertEquals(166, bundle.myTeams.size)
        assertTrue(bundle.dmaDirectory.isNotEmpty())
        l.loadBundledConfig()
        assertEquals(1, calls)
        assertTrue(reported.isEmpty())
    }
}
