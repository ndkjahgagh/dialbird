package com.dialbird.app

import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.api.LibMpvLiveEdgeMath
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class WaveP21ARemediationTest {

    private class CountingPreferencesStore(
        private val delegate: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    ) : PreferencesStore by delegate {
        val editCalls = AtomicInteger(0)
        val syncCommitCalls = AtomicInteger(0)
        val asyncApplyCalls = AtomicInteger(0)
        val stringReads = AtomicInteger(0)

        override fun getString(key: String, defaultValue: String?): String? {
            stringReads.incrementAndGet()
            return delegate.getString(key, defaultValue)
        }

        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            editCalls.incrementAndGet()
            if (commit) syncCommitCalls.incrementAndGet() else asyncApplyCalls.incrementAndGet()
            return delegate.edit(commit, block)
        }
    }

    private fun jsonResponse(req: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun m194_batchUserSyncTombstonesPerformSingleCommit() {
        val tmpDir = Files.createTempDirectory("dialbird-p21a-m194-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val prefs = CountingPreferencesStore()
        val repo = UserSyncRepository(
            db = db,
            prefs = prefs,
            secretProvider = InMemorySecretStore(),
            nowMs = { 1_700_000_000_000L },
        )
        try {
            val groups = (1..50).map { "Group $it" }
            repo.recordGroupPrefsUpdated(groups, timestampMs = 1_700_000_000_100L)
            assertEquals(1, prefs.editCalls.get())

            val chIds = (1..50).map { "ch_$it" }
            repo.recordChannelPrefsUpdated(chIds, timestampMs = 1_700_000_000_200L)
            assertEquals(2, prefs.editCalls.get())

            repo.recordChannelPrefsDeleted(chIds.take(10), timestampMs = 1_700_000_000_300L)
            assertEquals(3, prefs.editCalls.get())

            repo.recordFavoriteChanges(
                profileId = "default",
                addedChannelIds = listOf("ch_1", "ch_2"),
                removedChannelIds = listOf("ch_3", "ch_4"),
                timestampMs = 1_700_000_000_400L,
            )
            assertEquals(4, prefs.editCalls.get())

            val state = repo.loadTombstones()
            assertEquals(50, state.groupPrefUpdatedAt.size)
            assertEquals(40, state.channelPrefUpdatedAt.size)
            assertEquals(10, state.channelPrefTombstones.size)
            assertEquals(2, state.favoriteUpdatedAt.size)
            assertEquals(2, state.favoriteTombstones.size)
        } finally {
            db.close()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun m196_precomputedSportsIdsMatchUncachedAutoFillPicks() {
        val src = PlaylistSourceEntity(
            id = "s1",
            name = "Main",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.entries.first().name,
            maxConnections = 4,
            enabled = true,
        )
        val channels = listOf(
            ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "https://cdn.example.com/1.ts", title = "ESPN HD", bucket = "US Sports", visibility = "visible", heightPx = 1080),
            ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "https://cdn.example.com/2.ts", title = "NFL Network", bucket = "US Sports", visibility = "visible", heightPx = 1080),
            ChannelEntity(channelId = "c3", sourceId = "s1", streamRef = "https://cdn.example.com/3.ts", title = "Cooking TV", bucket = "Lifestyle", visibility = "visible", heightPx = 1080),
            ChannelEntity(channelId = "c4", sourceId = "s1", streamRef = "https://cdn.example.com/4.ts", title = "FS1", bucket = "US Sports", visibility = "standby", heightPx = 1080),
        )
        val precomputed = MultiViewBudgetPolicy.computeEligibleSportsIds(channels)
        assertEquals(setOf("c1", "c2", "c4"), precomputed)

        val uncached = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = channels,
            sourcesById = mapOf("s1" to src),
            maxTiles = 2,
            peerPool = channels,
        )
        val cached = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = channels,
            sourcesById = mapOf("s1" to src),
            maxTiles = 2,
            peerPool = channels,
            precomputedSportsIds = precomputed,
        )
        assertEquals(uncached.map { it.channelId }, cached.map { it.channelId })
    }

    @Test
    fun profileCleanupPreservesOtherProfilesAndConcurrentWatchlistUpdates() {
        val prefs = CountingPreferencesStore()
        val removed = VodWatchlistItem("removed", "movie:1", "movie", "1", title = "First")
        val kept = removed.copy(profileId = "kept", deleted = true)
        val rule = FollowedProgrammeRule(id = "fp1", profileId = "removed", titleQuery = "News")
        val keptRule = rule.copy(id = "fp2", profileId = "kept", deleted = true)
        UxPreferencesStore.replaceVodWatchlistAll(prefs, listOf(removed, kept))
        UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(rule, keptRule))
        val addition = kept.copy(itemKey = "movie:2", itemId = "2", deleted = false)
        val writerReady = java.util.concurrent.CountDownLatch(1)
        val gate = java.util.concurrent.CountDownLatch(1)
        val writer = java.util.concurrent.FutureTask {
            writerReady.countDown()
            gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
            UxPreferencesStore.toggleVodWatchlistItem(prefs, "kept", addition, addition.itemKey, nowMs = 10L)
        }
        val writerThread = Thread(writer, "p21a-watchlist-writer").apply { isDaemon = true }
        writerThread.start()
        try {
            assertTrue(writerReady.await(5, java.util.concurrent.TimeUnit.SECONDS))
            gate.countDown()
            UxPreferencesStore.removeProfilePersonalization(prefs, "removed")
            writer.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            gate.countDown()
            writerThread.join(5_000L)
        }
        val items = UxPreferencesStore.readVodWatchlist(prefs, includeDeleted = true)
        assertEquals(setOf("movie:1", "movie:2"), items.map { it.itemKey }.toSet())
        assertTrue(items.all { it.profileId == "kept" })
        assertTrue(items.single { it.itemKey == kept.itemKey }.deleted)
        assertEquals(listOf(keptRule), UxPreferencesStore.readFollowedProgrammes(prefs, includeDeleted = true))
    }

    @Test
    fun m205_singlePassWatchlistAndFollowedTogglesUseAsyncApplyAndPreserveCorruptJson() {
        val prefs = CountingPreferencesStore()
        val item = VodWatchlistItem(
            profileId = "default",
            itemKey = "movie:42",
            itemKind = "movie",
            itemId = "42",
            title = "Test Movie",
        )
        val (added, listAfterAdd) = UxPreferencesStore.toggleVodWatchlistItem(
            prefs = prefs,
            profileId = "default",
            item = item,
            effectiveKey = "movie:42",
            nowMs = 1_000L,
            commit = false,
        )
        assertTrue(added)
        assertEquals(1, listAfterAdd.size)
        assertEquals(1, prefs.stringReads.get())
        assertEquals(0, prefs.syncCommitCalls.get())
        assertEquals(1, prefs.asyncApplyCalls.get())

        val (addedSecond, listAfterRemove) = UxPreferencesStore.toggleVodWatchlistItem(
            prefs = prefs,
            profileId = "default",
            item = item,
            effectiveKey = "movie:42",
            nowMs = 2_000L,
            commit = false,
        )
        assertFalse(addedSecond)
        assertTrue(listAfterRemove.isEmpty())
        assertEquals(2, prefs.stringReads.get())
        assertEquals(0, prefs.syncCommitCalls.get())
        assertEquals(2, prefs.asyncApplyCalls.get())

        val (createdRule, rulesAfterAdd) = UxPreferencesStore.toggleFollowedProgramme(
            prefs = prefs,
            profileId = "default",
            titleQuery = "Texans",
            channelId = null,
            createRule = {
                FollowedProgrammeRule(
                    id = "fp_1",
                    profileId = "default",
                    titleQuery = "Texans",
                    createdAtEpochMs = 3_000L,
                    updatedAtEpochMs = 3_000L,
                )
            },
            nowMs = 3_000L,
            commit = false,
        )
        assertEquals("fp_1", createdRule?.id)
        assertEquals(1, rulesAfterAdd.size)
        assertEquals(0, prefs.syncCommitCalls.get())

        // Corrupt JSON must not be overwritten.
        prefs.edit(commit = true) { putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, "{not-valid-json") }
        val writesBefore = prefs.editCalls.get()
        val (corruptAdded, corruptList) = UxPreferencesStore.toggleVodWatchlistItem(
            prefs = prefs,
            profileId = "default",
            item = item,
            effectiveKey = "movie:42",
            nowMs = 4_000L,
            commit = false,
        )
        assertFalse(corruptAdded)
        assertTrue(corruptList.isEmpty())
        assertEquals(writesBefore, prefs.editCalls.get())
    }

    @Test
    fun m208_stalkerGuideStreamingAsyncParsesBothLayoutsAndBatches() = runBlocking {
        val payloadMode = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val action = req.url.queryParameter("action")
                when (action) {
                    "handshake" -> jsonResponse(req, 200, """{"js":{"token":"tok123"}}""")
                    "get_profile" -> jsonResponse(req, 200, """{"js":{"id":"1","blocked":"0"}}""")
                    "get_epg_info" -> {
                        val body = when (payloadMode.get()) {
                            0 -> """{"js":{"data":{"10":[{"start_timestamp":"1000","stop_timestamp":"2000","name":"Game A","descr":"Desc A"},{"start_timestamp":"2000","stop_timestamp":"3000","name":"Game B","descr":"Desc B"}],"999":[{"start_timestamp":"1000","stop_timestamp":"2000","name":"Ignored","descr":""}],"20":[{"start_timestamp":"3000","stop_timestamp":"4000","name":"Game C","descr":"Desc C"}]}}}"""
                            1 -> """{"js":{"10":[{"start_timestamp":"5000","stop_timestamp":"6000","name":"Direct Map Show","descr":"Direct"}]}}"""
                            else -> """{"js":{"data":{}}}"""
                        }
                        jsonResponse(req, 200, body)
                    }
                    else -> jsonResponse(req, 404, """{"js":null}""")
                }
            }
            .build()

        val secrets = SourceSecrets(
            portalUrl = "https://portal.example.com/portal.php",
            portalMac = "00:1A:79:11:22:33",
        )
        val portal = StalkerPortal(secrets, "DialbirdTest/1.0", IptvHttpClient(okHttp)).connectAsync()

        val batches = ArrayList<Int>()
        val collected = ArrayList<String>()
        val count0 = portal.guideStreamingAsync(
            sourceId = "src1",
            channelIds = mapOf("10" to "espn.us", "20" to "nfl.us"),
            batchSize = 2,
        ) { chunk ->
            batches.add(chunk.size)
            collected.addAll(chunk.map { "${it.tvgIdLower}:${it.title}" })
        }
        assertEquals(3, count0)
        assertEquals(listOf(2, 1), batches)
        assertEquals(listOf("espn.us:Game A", "espn.us:Game B", "nfl.us:Game C"), collected)

        payloadMode.set(1)
        val direct = buildList {
            portal.guideStreamingAsync("src1", mapOf("10" to "espn.us")) { addAll(it) }
        }
        assertEquals(1, direct.size)
        assertEquals("Direct Map Show", direct.first().title)

        payloadMode.set(2)
        val emptyCount = portal.guideStreamingAsync("src1", mapOf("10" to "espn.us"), batchSize = 2) {}
        assertEquals(0, emptyCount)
    }

    @Test
    fun anExplicitZeroOptsAChannelOutOfTheHeaderCatchupDefault() {
        val entries = listOf("tvg-rec=\"0\"", "catchup-days=\"0\"", "", "catchup-days=\"0\" catchup=\"append\"")
        val m3u = buildString {
            appendLine("""#EXTM3U catchup="append" catchup-days="7" catchup-source="&cutv={Y}-{m}-{d}"""")
            entries.forEachIndexed { index, attrs ->
                appendLine("""#EXTINF:-1 tvg-id="ch$index" $attrs group-title="News",Channel $index""")
                appendLine("https://cdn.example.com/live/$index.ts")
            }
        }
        val rows = M3uStreamParser.parse(
            text = m3u, redactionCtx = UrlRedactionContext(sourceId = "s1"), includeSportsReplayVod = false,
        ).candidates
        assertEquals(listOf(false, false, true, true), rows.map { it.hasCatchup })
        for (declined in rows.take(2)) {
            assertEquals("", declined.catchupType)
            assertEquals("", declined.catchupSource)
            assertEquals(0, declined.catchupDays)
        }
        assertEquals(7, rows[2].catchupDays)
        assertEquals("append", rows[3].catchupType)
    }

    @Test
    fun m218_m219_p07_m3uHeaderCatchupRelativeSourceAndVodFastSkip() {
        val m3u = """
            #EXTM3U catchup="append" catchup-days="7" catchup-source="&cutv={Y}-{m}-{d}" catchup-correction="1"
            #EXTINF:-1 tvg-id="espn.us" group-title="US Sports",ESPN HD
            https://cdn.example.com/live/espn.ts
            #EXTINF:-1 tvg-id="nfl.us" group-title="US Sports",NFL Network
            https://cdn.example.com/live/nfl.ts
            #EXTINF:-1 tvg-id="vod1" group-title="Movies",Some Movie
            https://cdn.example.com/movie/12345.mp4
        """.trimIndent()

        val redactionCtx = UrlRedactionContext(sourceId = "s1")
        val parsed = M3uStreamParser.parse(
            text = m3u,
            redactionCtx = redactionCtx,
            includeSportsReplayVod = false,
        )
        assertEquals(2, parsed.candidates.size)
        val espn = parsed.candidates[0]
        assertTrue(espn.hasCatchup)
        assertEquals("append", espn.catchupType)
        assertEquals(7, espn.catchupDays)
        assertEquals("&cutv={Y}-{m}-{d}", espn.catchupSource)
        assertEquals(60, parsed.entryExtensionsByStreamRef[espn.streamRef]?.catchupCorrectionMinutes)

        assertTrue(M3uStreamParser.isAllowedCatchupSource("&cutv={Y}-{m}-{d}", StreamUrlResolver::isPublicNonLanHttpUrl))
        assertTrue(M3uStreamParser.isAllowedCatchupSource("archive.m3u8?start={utc}", StreamUrlResolver::isPublicNonLanHttpUrl))
        assertFalse(M3uStreamParser.isAllowedCatchupSource("//evil.example.com/x", StreamUrlResolver::isPublicNonLanHttpUrl))
        assertFalse(M3uStreamParser.isAllowedCatchupSource("javascript:alert(1)", StreamUrlResolver::isPublicNonLanHttpUrl))

        // M219 origin-escape guard for relative templates with format literals.
        val secrets = SourceSecrets()
        val smuggledChannel = ChannelEntity(
            channelId = "c_smuggle",
            sourceId = "s1",
            title = "Test",
            streamRef = "https://good.example.com/live/1.ts",
            hasCatchup = true,
            catchupType = "default",
            catchupSource = "{utc:'https'}://evil.example.com/steal.ts",
        )
        val prog = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "espn.us",
            startEpochSec = 1_700_000_000L,
            endEpochSec = 1_700_003_600L,
            title = "Past Game",
        )
        val smuggledReq = StreamUrlResolver.resolveCatchupPlayback(
            channel = smuggledChannel,
            program = prog,
            source = null,
            secrets = secrets,
            nowEpochSec = 1_700_010_000L,
        )
        assertEquals("", smuggledReq?.url.orEmpty())
    }

    @Test
    fun p11_conditionalHeadersPreservedAcrossRedirects() {
        assertTrue("if-none-match" in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS)
        assertTrue("if-modified-since" in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS)
    }

    @Test
    fun p43_stalkerSharedSessionCacheReusesAndInvalidates() {
        StalkerPortal.clearSharedSessions()
        try {
            val s1 = SourceSecrets(portalUrl = "https://portal.example.com/c/", portalMac = "00:1A:79:AA:BB:CC")
            val p1 = StalkerPortal.getOrCreateSharedSession("src_a", s1, "UA/1")
            val p2 = StalkerPortal.getOrCreateSharedSession("src_a", s1, "UA/1")
            assertSame(p1, p2)

            val p3 = StalkerPortal.getOrCreateSharedSession("src_a", s1, "UA/2")
            assertNotSame(p1, p3)

            StalkerPortal.invalidateSharedSession("src_a")
            val p4 = StalkerPortal.getOrCreateSharedSession("src_a", s1, "UA/2")
            assertNotSame(p3, p4)
        } finally {
            StalkerPortal.clearSharedSessions()
        }
    }

    @Test
    fun m224_libMpvLiveEdgeMathHandlesLiveSeekableAndEdgeCases() {
        assertEquals(
            15_000L,
            LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = true, isSeekable = true, timePosSec = 45.0, cacheEndSec = 60.0),
        )
        assertEquals(
            0L,
            LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = true, isSeekable = true, timePosSec = 62.0, cacheEndSec = 60.0),
        )
        assertNull(LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = false, isSeekable = true, timePosSec = 10.0, cacheEndSec = 60.0))
        assertNull(LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = true, isSeekable = false, timePosSec = 10.0, cacheEndSec = 60.0))
        assertNull(LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = true, isSeekable = true, timePosSec = Double.NaN, cacheEndSec = 60.0))
        assertNull(LibMpvLiveEdgeMath.computeLiveOffsetMs(isLive = true, isSeekable = true, timePosSec = 10.0, cacheEndSec = 0.0))

        assertEquals(
            59.0,
            LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(isLive = true, isSeekable = true, cacheEndSec = 60.0)!!,
            0.001,
        )
        assertEquals(
            0.0,
            LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(isLive = true, isSeekable = true, cacheEndSec = 0.5)!!,
            0.001,
        )
        assertNull(LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(isLive = false, isSeekable = true, cacheEndSec = 60.0))
        assertNull(LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(isLive = true, isSeekable = false, cacheEndSec = 60.0))
    }
}
