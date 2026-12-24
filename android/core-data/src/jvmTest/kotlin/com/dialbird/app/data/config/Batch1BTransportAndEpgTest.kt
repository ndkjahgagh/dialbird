package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch1BTransportAndEpgTest {

    @Test
    fun headUnsupportedCacheNormalizesOriginsExpiresAndInvalidatesBySource() {
        var nowMs = 1_000L
        val cache = HeadUnsupportedCache(maxEntries = 2, ttlMs = 5_000L, clockMs = { nowMs })

        assertFalse(cache.isHeadUnsupported("src1", "https://example.com/a/b?token=secret"))
        cache.recordHeadUnsupported("src1", "https://user:pass@EXAMPLE.COM:443/live/stream.ts?k=v")
        assertTrue(cache.isHeadUnsupported("src1", "https://example.com/other/path"))
        assertFalse(cache.isHeadUnsupported("src2", "https://example.com/other/path"))
        assertEquals("src1|https://example.com", cache.buildKey("src1", "https://user:pass@EXAMPLE.COM:443/x?y=1"))
        assertEquals("src1|http://example.com:8080", cache.buildKey("src1", "http://example.com:8080/x"))

        // TTL expiry
        nowMs += 5_000L
        assertFalse(cache.isHeadUnsupported("src1", "https://example.com/other/path"))

        // LRU bound (maxEntries = 2)
        cache.recordHeadUnsupported("src1", "https://a.example.com/1")
        cache.recordHeadUnsupported("src1", "https://b.example.com/2")
        cache.recordHeadUnsupported("src2", "https://c.example.com/3")
        assertFalse(cache.isHeadUnsupported("src1", "https://a.example.com/1"))
        assertTrue(cache.isHeadUnsupported("src1", "https://b.example.com/2"))
        assertTrue(cache.isHeadUnsupported("src2", "https://c.example.com/3"))

        // Source-scoped invalidation
        cache.invalidateSource("src1")
        assertFalse(cache.isHeadUnsupported("src1", "https://b.example.com/2"))
        assertTrue(cache.isHeadUnsupported("src2", "https://c.example.com/3"))
    }

    @Test
    fun xtreamTimeshiftFormatDiscoveryPersistsAllowlistedFormatsAndStepsCandidates() {
        val prefs = InMemoryPreferencesStore()
        try {
            CatchupTemplateEngine.setXtreamTimeshiftFormat("src_ts", "yyyy-MM-dd-HH-mm", prefs)
            assertEquals("yyyy-MM-dd-HH-mm", CatchupTemplateEngine.getXtreamTimeshiftFormat("src_ts"))

            // Reject non-allowlisted format
            CatchupTemplateEngine.setXtreamTimeshiftFormat("src_ts", "BAD/FORMAT", prefs)
            assertEquals("yyyy-MM-dd-HH-mm", CatchupTemplateEngine.getXtreamTimeshiftFormat("src_ts"))

            // Hydrate from persisted prefs
            CatchupTemplateEngine.hydrateXtreamTimeshiftFormats(prefs)
            assertEquals("yyyy-MM-dd-HH-mm", CatchupTemplateEngine.getXtreamTimeshiftFormat("src_ts"))

            // Candidate traversal skips current and already tried
            val tried = mutableSetOf("yyyy-MM-dd:HH-mm")
            val next1 = CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat("yyyy-MM-dd:HH-mm", tried)
            assertEquals("yyyy-MM-dd-HH-mm", next1)
            tried.add(next1!!)
            val next2 = CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat(next1, tried)
            assertEquals("yyyy-MM-dd_HH-mm", next2)
            tried.add(next2!!)
            val next3 = CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat(next2, tried)
            assertEquals("yyyy-MM-dd'T'HH:mm", next3)
            tried.add(next3!!)
            val next4 = CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat(next3, tried)
            assertEquals("php|yyyy-MM-dd:HH-mm", next4)
            tried.add(next4!!)
            assertNull(CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat(next4, tried))

            CatchupTemplateEngine.setXtreamTimeshiftFormat("src_ts", next4, prefs)
            CatchupTemplateEngine.hydrateXtreamTimeshiftFormats(prefs)
            assertEquals(next4, CatchupTemplateEngine.getXtreamTimeshiftFormat("src_ts"))

            CatchupTemplateEngine.removeXtreamTimeshiftFormat("src_ts", prefs)
            assertEquals(
                CatchupTemplateEngine.DEFAULT_XTREAM_TIMESHIFT_FORMAT,
                CatchupTemplateEngine.getXtreamTimeshiftFormat("src_ts"),
            )
        } finally {
            CatchupTemplateEngine.removeXtreamTimeshiftFormat("src_ts", prefs)
        }
    }

    @Test
    fun learnedQueryFormBuildsCatchupForBothXtreamReferenceKinds() {
        val prefs = InMemoryPreferencesStore()
        val strict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        fun resolve(streamRef: String, secrets: SourceSecrets, sourceType: SourceType) = StreamUrlResolver.resolveManualArchivePlayback(
            channel = ChannelEntity(
                channelId = "c", sourceId = "src_php", streamRef = streamRef, title = "One",
                hasCatchup = true, catchupType = "xc", catchupDays = 3,
            ),
            source = PlaylistSourceEntity(
                id = "src_php", name = "P", sourceType = sourceType.name, classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            ),
            secrets = secrets,
            startEpochSec = 1_700_240_800L, durationMinutes = 90, nowEpochSec = 1_700_250_000L,
        )?.url
        fun xtream(base: String) = SourceSecrets(xtreamBaseUrl = base, xtreamUsername = "demo", xtreamPassword = "a+b&c")
        try {
            CatchupTemplateEngine.setXtreamTimeshiftFormat("src_php", "php|yyyy-MM-dd:HH-mm", prefs)
            val query = "stream=42&start=2023-11-17:17-06&duration=90"
            assertEquals(
                "https://tv.example.com/streaming/timeshift.php?username=demo&password=a%2Bb%26c&$query",
                resolve("xtream:live:42.ts", xtream("https://tv.example.com"), SourceType.XTREAM),
            )
            assertEquals(
                "https://tv.example.com/streaming/timeshift.php?username=demo&password=pass&$query&extra=1",
                resolve("https://tv.example.com/live/demo/pass/42.ts?extra=1", SourceSecrets(), SourceType.M3U_PLAYLIST),
            )
            assertTrue(CatchupTemplateEngine.isXtreamTimeshiftUrl("https://tv.example.com/streaming/timeshift.php?$query"))
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
            val plain = resolve("xtream:live:42.ts", xtream("http://tv.example.com"), SourceType.XTREAM)!!
            assertFalse(StreamUrlResolver.isCredentialSafeTransport(plain, credentialed = false))
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(strict)
            CatchupTemplateEngine.removeXtreamTimeshiftFormat("src_php", prefs)
        }
    }

    @Test
    fun aDeviceIdBeforeTheTokenIsNotTakenAsThePlaylistToken() {
        val playlist = "https://list.example.com/list.m3u8?sn=1&device_id=tv1&device_id2=tv2&token=SECRET"
        assertEquals("SECRET", StreamUrlResolver.extractTokenFromUrl(playlist))
        assertEquals(
            "https://list.example.com/list.m3u8?sn=***&device_id=***&device_id2=***&token=***",
            StreamUrlResolver.redactSecretsForLog(playlist, SourceSecrets()),
        )
    }

    @Test
    fun guideHealthDetectsFrozenHorizonOnlyWhenUnchangedOrExpired() {
        val store = GuideHealthStore(storagePath = null)
        val t0 = 1_700_000_000L
        val horizon = t0 + 4L * 86_400L

        store.recordGuideResult(
            sourceId = "s1",
            sourceName = "Provider",
            attemptEpochSec = t0,
            succeeded = true,
            epgConfigured = true,
            programsParsedRaw = 100,
            programsUnmatchedChannel = 0,
            programsKept = 100,
            emptyFeedReturned = false,
            errorMessage = "",
            nowMs = t0 * 1000L,
            maxProgramEndEpochSec = horizon,
        )
        val entry0 = store.snapshot()["s1"]!!
        assertEquals(horizon, entry0.maxProgramEndEpochSec)
        assertEquals(t0, entry0.lastHorizonAdvanceEpochSec)
        assertFalse(GuideHealthPolicy.isHorizonFrozen(entry0, t0 + 3600L))

        // Sync 49h later with SAME horizon -> advance timestamp must NOT move, horizonFrozen = true
        val tFrozen = t0 + 49L * 3600L
        store.recordGuideResult(
            sourceId = "s1",
            sourceName = "Provider",
            attemptEpochSec = tFrozen,
            succeeded = true,
            epgConfigured = true,
            programsParsedRaw = 100,
            programsUnmatchedChannel = 0,
            programsKept = 100,
            emptyFeedReturned = false,
            errorMessage = "",
            nowMs = tFrozen * 1000L,
            maxProgramEndEpochSec = horizon,
        )
        val entryFrozen = store.snapshot()["s1"]!!
        assertEquals(t0, entryFrozen.lastHorizonAdvanceEpochSec)
        assertTrue(GuideHealthPolicy.isHorizonFrozen(entryFrozen, tFrozen))

        val src = PlaylistSourceEntity(
            id = "s1",
            name = "Provider",
            sourceType = "XTREAM",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            enabled = true,
            lastSyncEpochSec = tFrozen,
            lastSyncChannelCount = 20,
            lastSyncEpgCount = 100,
        )
        val frozenSummary = GuideHealthPolicy.evaluate(
            enabledSources = listOf(src),
            entriesBySourceId = mapOf("s1" to entryFrozen),
            extraEpgSources = emptyList(),
            totalVisibleChannels = 20,
            totalGuidePrograms = 100,
            isSyncing = false,
            nowEpochSec = tFrozen,
        )
        assertEquals(GuideHealthStatus.GUIDE_STALE, frozenSummary.status)
        assertTrue(frozenSummary.horizonFrozen)
        assertTrue(frozenSummary.shouldShowBanner)
        assertEquals(listOf("Provider"), frozenSummary.affectedSourceNames)

        // Sync with strictly higher horizon clears frozen flag
        store.recordGuideResult(
            sourceId = "s1",
            sourceName = "Provider",
            attemptEpochSec = tFrozen + 60L,
            succeeded = true,
            epgConfigured = true,
            programsParsedRaw = 110,
            programsUnmatchedChannel = 0,
            programsKept = 110,
            emptyFeedReturned = false,
            errorMessage = "",
            nowMs = (tFrozen + 60L) * 1000L,
            maxProgramEndEpochSec = horizon + 86_400L,
        )
        val entryRecovered = store.snapshot()["s1"]!!
        assertEquals(tFrozen + 60L, entryRecovered.lastHorizonAdvanceEpochSec)
        assertFalse(GuideHealthPolicy.isHorizonFrozen(entryRecovered, tFrozen + 60L))
    }

    @Test
    fun l238_epgHorizonCapsFarFutureOutlierAndAdoptsLoweredHorizonOnNextSync() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val t0 = 1_700_000_000L
            // Single far-future outlier (e.g. +365 days) must be capped at startEpochSec + 86400
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "news.us",
                        startEpochSec = t0,
                        endEpochSec = t0 + 3_600L,
                        title = "Normal Show",
                    ),
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "news.us",
                        startEpochSec = t0 + 3_600L,
                        endEpochSec = t0 + 365L * 86_400L,
                        title = "Far-Future Outlier",
                    ),
                ),
            )
            val cappedMax = db.epgProgramDao().maxEndEpochSecForSource("s1")
            assertEquals(t0 + 3_600L + 86_400L, cappedMax)

            // When the outlier disappears on a subsequent sync, GuideHealthStore adopts the lowered horizon
            // rather than retaining the old high-water mark, so GuideHealthPolicy flags it when expired.
            val store = GuideHealthStore(storagePath = null)
            store.recordGuideResult(
                sourceId = "s1",
                sourceName = "Provider",
                attemptEpochSec = t0,
                succeeded = true,
                epgConfigured = true,
                programsParsedRaw = 2,
                programsUnmatchedChannel = 0,
                programsKept = 2,
                emptyFeedReturned = false,
                errorMessage = "",
                nowMs = t0 * 1000L,
                maxProgramEndEpochSec = cappedMax!!,
            )
            val loweredHorizon = t0 + 3_600L
            store.recordGuideResult(
                sourceId = "s1",
                sourceName = "Provider",
                attemptEpochSec = t0 + 1_800L,
                succeeded = true,
                epgConfigured = true,
                programsParsedRaw = 1,
                programsUnmatchedChannel = 0,
                programsKept = 1,
                emptyFeedReturned = false,
                errorMessage = "",
                nowMs = (t0 + 1_800L) * 1000L,
                maxProgramEndEpochSec = loweredHorizon,
            )
            val loweredEntry = store.snapshot()["s1"]!!
            assertEquals(loweredHorizon, loweredEntry.maxProgramEndEpochSec)
            assertEquals(t0 + 1_800L, loweredEntry.lastHorizonAdvanceEpochSec)
            assertTrue(GuideHealthPolicy.isHorizonFrozen(loweredEntry, loweredHorizon + 60L))
        } finally {
            db.close()
        }
    }
}
