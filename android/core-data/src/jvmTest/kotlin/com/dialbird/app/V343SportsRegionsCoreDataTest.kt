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

    private fun resolveBundledConfigText(): String {
        val fileName = SportsConfigLoader.BUNDLED_CONFIG_FILE_NAME
        javaClass.getResourceAsStream("/dialbird/$fileName")?.use { stream ->
            return stream.readBytes().toString(Charsets.UTF_8)
        }
        val relCandidates = listOf(
            "app/src/main/assets/$fileName",
            "android/app/src/main/assets/$fileName",
        )
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val cur = dir ?: return@repeat
            for (rel in relCandidates) {
                val candidate = File(cur, rel)
                if (candidate.isFile) {
                    return candidate.readText(Charsets.UTF_8)
                }
            }
            dir = cur.parentFile
        }
        error("missing $fileName relative to ${System.getProperty("user.dir")}")
    }

    private fun realBundle(): SportsConfigBundle =
        loader.decodeConfigBundle(resolveBundledConfigText())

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
    fun realBundleLoadsThroughProviderAndIsCachedPerInstance() {
        val raw = resolveBundledConfigText()
        var calls = 0
        val reported = ArrayList<Throwable>()
        val l = SportsConfigLoader(rawConfigProvider = { calls++; raw }, onDecodeFailure = { reported += it })
        val bundle = l.loadBundledConfig()
        assertTrue(bundle.regions.size >= 40, "expected >= 40 regions, got ${bundle.regions.size}")
        assertTrue(bundle.regions.any { it.key.equals("BOSTON", ignoreCase = true) })
        assertTrue(bundle.scoreboards.size >= 10, "expected >= 10 scoreboards, got ${bundle.scoreboards.size}")
        assertTrue(bundle.myTeams.size >= 100, "expected >= 100 myTeams, got ${bundle.myTeams.size}")
        assertTrue(bundle.dmaDirectory.isNotEmpty())
        l.loadBundledConfig()
        assertEquals(1, calls)
        assertTrue(reported.isEmpty())
    }
}
