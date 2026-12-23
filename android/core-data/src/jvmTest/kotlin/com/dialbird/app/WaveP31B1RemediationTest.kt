package com.dialbird.app

import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LanHttpFrameParser
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.runWithScopedEpgFtsRefresh
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.HlsMediaPlaylist
import com.dialbird.app.recording.HlsMediaRendition
import com.dialbird.app.recording.HlsMultivariantPlaylist
import com.dialbird.app.recording.HlsSegment
import com.dialbird.app.recording.HlsVariant
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.Scte35TsScanner
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.TeamCompetitor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.TimeZone as JavaTimeZone
import java.util.zip.GZIPInputStream

class WaveP31B1RemediationTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private fun newDummyCapture(dir: File): LiveCapture = LiveCapture(
        dir = dir,
        request = ResolvedPlaybackRequest(url = "https://cdn.example.com/live.m3u8", userAgent = "DialbirdTest/1.0"),
        endMs = System.currentTimeMillis() + 60_000L,
    )

    private fun mockHttpClient(handler: (String) -> Pair<Int, String>): IptvHttpClient {
        val ok = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val req = chain.request()
                    val (code, body) = handler(req.url.toString())
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code in 200..299) "OK" else "ERR")
                        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                },
            )
            .build()
        return IptvHttpClient(baseClient = ok)
    }

    // ==================== M37: HLS live reopen resumes after persistedLastKey ====================

    @Test
    fun m37_resolveInitialTrackNextResumesAfterPersistedLastKeyOnReopen() {
        val dir = Files.createTempDirectory("wave_p31b1_m37").toFile()
        try {
            val capture = newDummyCapture(dir)
            val playlist = HlsMediaPlaylist(
                baseUri = "https://cdn.example.com/live/index.m3u8",
                targetDurationUs = 6_000_000L,
                mediaSequence = 100L,
                hasEndTag = false,
                segments = listOf(
                    HlsSegment(url = "seg100.ts", durationUs = 6_000_000L),
                    HlsSegment(url = "seg101.ts", durationUs = 6_000_000L),
                    HlsSegment(url = "seg102.ts", durationUs = 6_000_000L),
                    HlsSegment(url = "seg103.ts", durationUs = 6_000_000L),
                ),
            )
            val lastCaptured = LiveCapture.SegmentKey(
                url = "https://cdn.example.com/live/seg101.ts",
                byteRangeOffset = 0L,
                byteRangeLength = -1L,
            )
            val nextSeq = capture.resolveInitialTrackNext(
                playlist = playlist,
                resume = null,
                persistedLastKey = lastCaptured,
            )
            assertEquals(102L, nextSeq)
            assertEquals(100L, capture.resolveInitialTrackNext(
                playlist, null, lastCaptured.copy(url = "https://cdn.example.com/live/seg70.ts"),
            ))
            assertEquals(103L, capture.resolveInitialTrackNext(playlist, null))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== M95: Local network outage classification ====================

    @Test
    fun m95_isLocalNetworkOutageDistinguishesLocalErrorsFromUpstreamHttp() {
        val dir = Files.createTempDirectory("wave_p31b1_m95").toFile()
        try {
            val capture = newDummyCapture(dir)
            assertTrue(capture.isLocalNetworkOutage(UnknownHostException("dns down")))
            assertTrue(capture.isLocalNetworkOutage(NoRouteToHostException("wifi dropped")))
            assertTrue(capture.isLocalNetworkOutage(ConnectException("network unreachable")))
            assertFalse(capture.isLocalNetworkOutage(ConnectException("Connection refused")))
            assertFalse(capture.isLocalNetworkOutage(IOException("wrapped", ConnectException("ECONNREFUSED"))))
            assertTrue(capture.isLocalNetworkOutage(IOException("wrapped", UnknownHostException("offline"))))
            assertFalse(capture.isLocalNetworkOutage(IOException("HTTP 404 Not Found")))
            assertFalse(capture.isLocalNetworkOutage(IllegalStateException("stream parse error")))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== M96: SCTE-35 discontinuity reset ====================

    @Test
    fun m96_scte35DiscontinuityClosesTheFirstCueAndResetsPacketAssembly() {
        val scanner = Scte35TsScanner(startElapsedMs = 0L)
        fun packet(pid: Int, section: String) = ByteArray(188) { 0xff.toByte() }.apply {
            this[0] = 0x47
            this[1] = (0x40 or (pid ushr 8)).toByte()
            this[2] = pid.toByte()
            this[3] = 0x10
            this[4] = 0
            section.chunked(2).forEachIndexed { i, byte -> this[5 + i] = byte.toInt(16).toByte() }
        }
        // CRC-valid PAT, PMT (SCTE-35 PID 0x200), and immediate 30-second splice_insert.
        val pat = packet(0, "00b00d0001c100000001e100e8f95e7d")
        val pmt = packet(0x100, "02b0120001c10000e101f00086e200f000883dc84a")
        val cue = packet(0x200, "fc302000000000000000fff00f050000000100f0fe002932e0000000000000eebf03ac")
        fun signal(at: Long) {
            scanner.feed(pat, 0, pat.size, at - 200L)
            scanner.feed(pmt, 0, pmt.size, at - 100L)
            scanner.feed(cue, 0, cue.size, at)
        }
        signal(10_000L)
        scanner.feed(pat, 0, 73, 24_000L)
        scanner.onDiscontinuity(25_000L)
        signal(60_000L)
        val markers = scanner.finish(endElapsedMs = 95_000L)
        assertEquals(listOf(10_000L to 25_000L, 60_000L to 90_000L), markers.map { it.startMs to it.endMs })
    }

    // ==================== M97: Muxed default audio keeps single-track ====================

    @Test
    fun m97_selectMasterAudioRenditionKeepsSingleTrackWhenDefaultAudioIsMuxed() {
        val dir = Files.createTempDirectory("wave_p31b1_m97").toFile()
        try {
            val capture = newDummyCapture(dir)
            val variant = HlsVariant(
                url = "https://cdn.example.com/v1080.m3u8",
                bandwidth = 5_000_000L,
                audioGroupId = "aud",
            )
            val masterMuxedDefault = HlsMultivariantPlaylist(
                baseUri = "https://cdn.example.com/master.m3u8",
                variants = listOf(variant),
                audios = listOf(
                    HlsMediaRendition(type = "AUDIO", groupId = "aud", name = "English", language = "en", url = null, isDefault = true),
                    HlsMediaRendition(type = "AUDIO", groupId = "aud", name = "Spanish", language = "es", url = "https://cdn.example.com/es.m3u8", isDefault = false),
                ),
            )
            assertNull(capture.selectMasterAudioRendition(masterMuxedDefault, variant))

            val masterSeparateDefault = HlsMultivariantPlaylist(
                baseUri = "https://cdn.example.com/master.m3u8",
                variants = listOf(variant),
                audios = listOf(
                    HlsMediaRendition(type = "AUDIO", groupId = "aud", name = "English", language = "en", url = "https://cdn.example.com/en.m3u8", isDefault = true),
                    HlsMediaRendition(type = "AUDIO", groupId = "aud", name = "Spanish", language = "es", url = "https://cdn.example.com/es.m3u8", isDefault = false),
                ),
            )
            assertEquals("https://cdn.example.com/en.m3u8", capture.selectMasterAudioRendition(masterSeparateDefault, variant)?.url)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== M153: Atomic playlist replace ====================

    @Test
    fun m153_moveReplacingReplacesExistingTargetAtomically() {
        val dir = Files.createTempDirectory("wave_p31b1_m153").toFile()
        try {
            val capture = newDummyCapture(dir)
            val dest = File(dir, "index.m3u8").apply { writeText("#EXTM3U\n#OLD\n") }
            val src = File(dir, "index.m3u8.tmp").apply { writeText("#EXTM3U\n#NEW\n") }
            capture.moveReplacing(src, dest)
            assertFalse(src.exists())
            assertEquals("#EXTM3U\n#NEW\n", dest.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== M92 & M93: Auto-DVR back-to-back & cross-channel dedup ====================

    @Test
    fun m92_autoDvrAllowsBackToBackShortEpisodesWithDifferentTitlesButDedupesSameTitle() {
        val nowSec = 1_800_000_000L
        val ch = ChannelEntity(
            channelId = "ch_1",
            sourceId = "src_1",
            title = "Comedy HD",
            tvgIdLower = "comedy.us",
            streamRef = "https://cdn.example.com/1.ts",
        )
        val rule = AutoDvrRuleEntity(
            id = "rule_kw",
            label = "Brief",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Brief",
            enabled = true,
            channelId = "ch_1",
        )
        val ep1 = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "comedy.us",
            startEpochSec = nowSec + 3600L,
            endEpochSec = nowSec + 4200L, // 10 min
            title = "Brief News Hour",
        )
        val ep2 = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "comedy.us",
            startEpochSec = nowSec + 4200L, // 10 min after ep1 start (<15m)
            endEpochSec = nowSec + 4800L,
            title = "Brief Sports Desk",
        )
        val ep1ShiftedSameTitle = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "comedy.us",
            startEpochSec = nowSec + 3900L, // +5 min shift, same title
            endEpochSec = nowSec + 4500L,
            title = "Brief News Hour",
        )
        val picks = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(ep1, ep2),
            channels = listOf(ch),
            existingRecordings = emptyList(),
            nowSec = nowSec,
        ).candidates
        assertEquals(2, picks.size)

        val existingEp1 = Recording(
            id = "rec_1",
            channelId = "ch_1",
            sourceId = "src_1",
            channelTitle = "Comedy HD",
            groupKey = "g",
            feedKey = "f",
            title = "Brief News Hour",
            startMs = (nowSec + 3600L) * 1000L,
            endMs = (nowSec + 4200L) * 1000L,
            status = Recording.SCHEDULED,
        )
        val picksAfterExisting = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(ep1ShiftedSameTitle, ep2),
            channels = listOf(ch),
            existingRecordings = listOf(existingEp1),
            nowSec = nowSec,
        ).candidates
        assertEquals(1, picksAfterExisting.size)
        assertEquals("Brief Sports Desk", picksAfterExisting.single().title)
    }

    @Test
    fun m93_autoDvrDeduplicatesOverlappingAiringsAcrossChannelsForUnpinnedRule() {
        val nowSec = 1_800_000_000L
        val chHd = ChannelEntity(
            channelId = "ch_hd",
            sourceId = "src_1",
            title = "ESPN HD",
            tvgIdLower = "espn.hd",
            streamRef = "https://cdn.example.com/hd.ts",
            heightPx = 1080,
            fpsTier = 60,
        )
        val chSd = ChannelEntity(
            channelId = "ch_sd",
            sourceId = "src_1",
            title = "ESPN SD",
            tvgIdLower = "espn.sd",
            streamRef = "https://cdn.example.com/sd.ts",
            heightPx = 480,
            fpsTier = 30,
        )
        val rule = AutoDvrRuleEntity(
            id = "rule_team",
            label = "Houston Texans",
            ruleType = AutoDvrRuleTypes.TEAM,
            matchQuery = "Houston Texans",
            enabled = true,
            channelId = null,
        )
        val pHd = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn.hd",
            startEpochSec = nowSec + 3600L,
            endEpochSec = nowSec + 14_400L,
            title = "Houston Texans at Kansas City Chiefs",
        )
        val pSd = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "espn.sd",
            startEpochSec = nowSec + 3600L,
            endEpochSec = nowSec + 14_400L,
            title = "Houston Texans at Kansas City Chiefs",
        )
        val picks = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(pSd, pHd),
            channels = listOf(chSd, chHd),
            existingRecordings = emptyList(),
            nowSec = nowSec,
        ).candidates
        assertEquals(1, picks.size)
        assertEquals("ch_hd", picks.single().channel.channelId)
    }

    // ==================== M241 & P13: Dismissed tombstone lifecycle & TEAM FTS skip ====================

    @Test
    fun m241_dismissedTombstoneHidesFromUiSuppressesAutoDvrAndClearsOnManualReschedule() = runBlocking {
        val db = newInMemoryDb()
        try {
            val dao = db.recordingDao()
            val nowMs = System.currentTimeMillis()
            val rec = Recording(
                id = "rec_m241",
                channelId = "ch_1",
                sourceId = "src_1",
                channelTitle = "ESPN",
                groupKey = "sports",
                feedKey = "f1",
                title = "Houston Texans Live",
                startMs = nowMs + 3_600_000L,
                endMs = nowMs + 7_200_000L,
                status = Recording.SCHEDULED,
            )
            dao.upsert(rec)
            assertEquals(1, dao.claimDeleting(rec.id))
            assertEquals(1, dao.dismissClaimedScheduled(rec.id))

            // Hidden from user-facing queries
            assertTrue(dao.getAll().isEmpty())
            assertTrue(dao.observe().first().isEmpty())

            // Visible to Auto-DVR planner and suppresses re-scheduling
            val allWithDismissed = dao.getAllIncludingDismissed()
            assertEquals(1, allWithDismissed.size)
            assertEquals(Recording.DISMISSED, allWithDismissed.single().status)

            val ch = ChannelEntity(
                channelId = "ch_1",
                sourceId = "src_1",
                title = "ESPN",
                tvgIdLower = "espn.us",
                streamRef = "https://cdn.example.com/1.ts",
            )
            val rule = AutoDvrRuleEntity(
                id = "r1",
                label = "Houston Texans",
                ruleType = AutoDvrRuleTypes.TEAM,
                matchQuery = "Houston Texans",
                enabled = true,
            )
            val prog = EpgProgramEntity(
                sourceId = "src_1",
                tvgIdLower = "espn.us",
                startEpochSec = rec.startMs / 1000L,
                endEpochSec = rec.endMs / 1000L,
                title = "Houston Texans Live",
            )
            val candidates = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                rules = listOf(rule),
                upcomingPrograms = listOf(prog),
                channels = listOf(ch),
                existingRecordings = allWithDismissed,
                nowSec = nowMs / 1000L,
            ).candidates
            assertTrue("Dismissed tombstone must suppress Auto-DVR re-schedule", candidates.isEmpty())

            // Manual re-schedule clears the slot tombstone cleanly
            assertEquals(1, dao.deleteDismissedAtSlot(rec.channelId, rec.startMs))
            assertTrue(dao.getAllIncludingDismissed().isEmpty())

            // Expired dismissed rows are pruned
            val expired = rec.copy(
                id = "rec_expired",
                startMs = nowMs - 7_200_000L,
                endMs = nowMs - 3_600_000L,
                status = Recording.DISMISSED,
            )
            dao.upsert(expired)
            assertEquals(1, dao.pruneExpiredDismissed(nowMs))
            assertTrue(dao.getAllIncludingDismissed().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun p13_teamRuleWithEmptyFtsResultDoesNotScheduleSubstringOnlyMatch() = runBlocking {
        val db = newInMemoryDb()
        try {
            val nowSec = System.currentTimeMillis() / 1000L
            val src = PlaylistSourceEntity(
                id = "src_1",
                name = "S1",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = "RAW_PROVIDER_SMART_FILTER",
            )
            val ch = ChannelEntity(
                channelId = "ch_1",
                sourceId = "src_1",
                title = "ESPN",
                tvgIdLower = "espn.us",
                streamRef = "https://cdn.example.com/1.ts",
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src_1",
                        tvgIdLower = "espn.us",
                        startEpochSec = nowSec + 3600L,
                        endEpochSec = nowSec + 7200L,
                        // Contains "texans" only inside a larger word so FTS token match returns 0 rows
                        // whereas unindexed LIKE '%texans%' would have matched.
                        title = "SuperTexansExtra Highlight Show",
                    ),
                ),
            )
            val rule = AutoDvrRuleEntity(
                id = "r_team",
                label = "Texans",
                ruleType = AutoDvrRuleTypes.TEAM,
                matchQuery = "Texans",
                enabled = true,
            )
            val (fetched, _) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                db = db,
                rules = listOf(rule),
                channels = listOf(ch),
                channelPrefs = emptyMap(),
                allSourcesById = mapOf("src_1" to src),
                enabledSourcesById = mapOf("src_1" to src),
                teamAliasesByQuery = emptyMap(),
                windowStartSec = nowSec,
                windowEndSec = nowSec + 86_400L,
            )
            assertTrue("TEAM rule with empty FTS hit should skip LIKE fallback", fetched.isEmpty())
        } finally {
            db.close()
        }
    }

    // ==================== M67: Dispatcharr paginated channel fetch & TTL cache ====================

    @Test
    fun m67_dispatcharrFetchServerChannelsUsesPaginationAndTtlCache() = runBlocking {
        val requestedUrls = ArrayList<String>()
        val http = mockHttpClient { url ->
            requestedUrls += url
            when {
                url.contains("page=1&page_size=1000") -> 200 to """{"count":2,"next":"http://192.168.1.50:9191/api/channels/channels/?page=2&page_size=1000","results":[{"id":1,"name":"Ch One","channel_number":1}]}"""
                url.contains("page=2&page_size=1000") -> 200 to """{"count":2,"next":null,"results":[{"id":2,"name":"Ch Two","channel_number":2}]}"""
                else -> 404 to "{}"
            }
        }
        val client = DispatcharrDvrClient(http = http)
        val cfg = DispatcharrConfig(baseUrl = "http://192.168.1.50:9191")
        val secrets = SourceSecrets(dispatcharrApiToken = "token123")

        val first = client.fetchServerChannels(cfg, secrets)
        assertEquals(2, first.size)
        assertEquals(2, requestedUrls.size)
        assertTrue(requestedUrls[0].endsWith("?page=1&page_size=1000"))

        // Second call within TTL hits cache without issuing HTTP requests
        val second = client.fetchServerChannels(cfg, secrets)
        assertEquals(2, second.size)
        assertEquals(2, requestedUrls.size)

        // forceRefresh bypasses cache
        val third = client.fetchServerChannels(cfg, secrets, forceRefresh = true)
        assertEquals(2, third.size)
        assertEquals(4, requestedUrls.size)

        // The forced refresh replaces the cached snapshot, so the next call is served without HTTP
        assertEquals(third, client.fetchServerChannels(cfg, secrets))
        assertEquals(4, requestedUrls.size)
    }

    // ==================== M71 & M72: Jellyfin scoped home ordering & library collection types ====================

    @Test
    fun m71_jellyfinScopedHomeSortsResumeAndLatestByRecencyAndInterleavesNextUp() = runBlocking {
        val seenUrls = ArrayList<String>()
        val http = mockHttpClient { url ->
            seenUrls += url
            when {
                url.contains("/Views") -> 200 to """{"Items":[{"Id":"libA","Name":"Movies A","CollectionType":"movies"},{"Id":"libB","Name":"Movies B","CollectionType":"movies"},{"Id":"libC","Name":"Excluded","CollectionType":"movies"}]}"""
                url.contains("/Items/Resume") && url.contains("ParentId=libA") ->
                    200 to """{"Items":[{"Id":"r1","Name":"Old Resume","Type":"Movie","UserData":{"LastPlayedDate":"2026-01-01T10:00:00Z"}}]}"""
                url.contains("/Items/Resume") && url.contains("ParentId=libB") ->
                    200 to """{"Items":[{"Id":"r2","Name":"New Resume","Type":"Movie","UserData":{"LastPlayedDate":"2026-05-01T10:00:00Z"}}]}"""
                url.contains("/Shows/NextUp") && url.contains("ParentId=libA") ->
                    200 to """{"Items":[{"Id":"nA1","Name":"A1","Type":"Episode"},{"Id":"nA2","Name":"A2","Type":"Episode"}]}"""
                url.contains("/Shows/NextUp") && url.contains("ParentId=libB") ->
                    200 to """{"Items":[{"Id":"nB1","Name":"B1","Type":"Episode"}]}"""
                url.contains("/Items/Latest") && url.contains("ParentId=libA") ->
                    200 to """[{"Id":"l1","Name":"Older Latest","Type":"Movie","DateCreated":"2026-02-01T00:00:00Z"}]"""
                url.contains("/Items/Latest") && url.contains("ParentId=libB") ->
                    200 to """[{"Id":"l2","Name":"Newer Latest","Type":"Movie","DateCreated":"2026-06-01T00:00:00Z"}]"""
                else -> 200 to """{"Items":[]}"""
            }
        }
        val client = JellyfinClient(httpClient = http)
        val cfg = JellyfinConfig(
            serverUrl = "http://192.168.1.40:8096",
            userId = "u1",
            accessToken = "tok",
            deviceId = "dev1",
        )
        val home = client.fetchHomeFeedAsync(
            config = cfg,
            allowedViewPredicate = { it.id in setOf("libA", "libB") },
        )
        assertTrue(seenUrls.any { it.contains("/Items/Latest") && it.contains("DateCreated") })
        assertEquals(listOf("r2", "r1"), home.resumeItems.map { it.id })
        assertEquals(listOf("l2", "l1"), home.latestItems.map { it.id })
        assertEquals(listOf("nA1", "nB1", "nA2"), home.nextUpItems.map { it.id })
    }

    @Test
    fun m72_jellyfinLibraryFetchMapsHomeVideosMusicVideosTrailersAndMixedTypes() = runBlocking {
        val seenUrls = ArrayList<String>()
        val http = mockHttpClient { url ->
            seenUrls += url
            200 to """{"Items":[],"TotalRecordCount":0,"StartIndex":0}"""
        }
        val client = JellyfinClient(httpClient = http)
        val cfg = JellyfinConfig(
            serverUrl = "http://192.168.1.40:8096",
            userId = "u1",
            accessToken = "tok",
            deviceId = "dev1",
        )
        client.fetchLibraryItemsAsync(cfg, parentId = "p1", collectionType = "homevideos")
        client.fetchLibraryItemsAsync(cfg, parentId = "p2", collectionType = "musicvideos")
        client.fetchLibraryItemsAsync(cfg, parentId = "p3", collectionType = "trailers")
        client.fetchLibraryItemsAsync(cfg, parentId = "p4", collectionType = "mixed")

        assertTrue(seenUrls[0].contains("IncludeItemTypes=Video"))
        assertTrue(seenUrls[1].contains("IncludeItemTypes=MusicVideo"))
        assertTrue(seenUrls[2].contains("IncludeItemTypes=Trailer"))
        assertTrue(seenUrls[3].contains("IncludeItemTypes=Movie,Series,Video"))
    }

    // ==================== M74: GuideSummaryCache preserves displayOffsetSeconds ====================

    @Test
    fun m74_strippedForSummaryPreservesDisplayOffsetSecondsWhenNormBlobNonEmpty() {
        val shifted = EpgProgramEntity(
            sourceId = "src_1",
            tvgIdLower = "news.us",
            startEpochSec = 1_700_000_000L,
            endEpochSec = 1_700_003_600L,
            title = "Evening News",
            normBlob = "evening news live",
        ).withAdditionalDisplayOffset(90)

        val stripped = shifted.strippedForSummary()
        assertEquals("", stripped.normBlob)
        assertEquals(1_700_005_400L, stripped.startEpochSec)
        assertEquals(1_700_000_000L, stripped.providerStartEpochSec())

        val src = PlaylistSourceEntity(
            id = "src_1",
            name = "S1",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            epgOffsetMinutes = 90,
        )
        val ch = ChannelEntity(
            channelId = "ch_1",
            sourceId = "src_1",
            title = "News",
            tvgIdLower = "news.us",
            streamRef = "https://cdn.example.com/1.ts",
        )
        val summary = GuideSummaryCache.buildSummaryMap(
            channels = listOf(ch),
            programs = listOf(
                EpgProgramEntity(
                    sourceId = "src_1",
                    tvgIdLower = "news.us",
                    startEpochSec = 1_700_000_000L,
                    endEpochSec = 1_700_003_600L,
                    title = "Evening News",
                    normBlob = "evening news live",
                ),
            ),
            channelPrefs = emptyMap(),
            sourcesById = mapOf("src_1" to src),
            nowEpochSec = 1_700_005_500L,
        )
        val out = summary["ch_1"]!!.single()
        assertEquals(1_700_005_400L, out.startEpochSec)
        assertEquals(1_700_000_000L, out.providerStartEpochSec())
    }

    // ==================== M75 & M263: College school qualifiers, gender/sport guards & US replay TZ ====================

    @Test
    fun m75_sportsMatcherRejectsCollegeSchoolCollisionsAndCrossSportOrGender() {
        assertFalse(SportsChannelMatcher.containsTeamToken(" OHIO STATE VS PENN STATE ", " OHIO ", isCollegeLeague = true))
        assertFalse(SportsChannelMatcher.containsTeamToken(" MICHIGAN STATE SPARTANS ", " MICHIGAN ", isCollegeLeague = true))
        assertFalse(SportsChannelMatcher.containsTeamToken(" NORTHERN ILLINOIS HUSKIES ", " ILLINOIS ", isCollegeLeague = true))
        assertTrue(SportsChannelMatcher.containsTeamToken(" ALABAMA AT TENNESSEE ", " ALABAMA ", isCollegeLeague = true))
        assertTrue(SportsChannelMatcher.containsTeamToken(" ALABAMA AT TENNESSEE ", " TENNESSEE ", isCollegeLeague = true))

        assertTrue(SportsChannelMatcher.hasConflictingSportOrGender(" NCAA WOMENS BASKETBALL ", "ncaab"))
        assertTrue(SportsChannelMatcher.hasConflictingSportOrGender(" COLLEGE SOCCER LIVE ", "cfb"))
        assertTrue(SportsChannelMatcher.hasConflictingSportOrGender(" COLLEGE SOFTBALL ", "college-baseball"))
        assertFalse(SportsChannelMatcher.hasConflictingSportOrGender(" NCAA WOMENS BASKETBALL ", "ncaaw"))
        assertFalse(SportsChannelMatcher.hasConflictingSportOrGender(" NFL SUNDAY FOOTBALL ", "nfl"))
    }

    @Test
    fun m263_usReplayDateMatchesEasternDateUnderNonUsLocalTimezone() {
        val prevTz = JavaTimeZone.getDefault()
        try {
            // 2026-10-12T00:30:00Z is 2026-10-11 20:30 EDT (America/New_York),
            // but 2026-10-12 09:30 JST (Asia/Tokyo).
            JavaTimeZone.setDefault(JavaTimeZone.getTimeZone("Asia/Tokyo"))
            val game = GameEventItem(
                gameId = "nfl_g1",
                espnEventId = "g1",
                league = "nfl",
                leagueLabel = "NFL",
                title = "Houston Texans at Dallas Cowboys",
                shortTitle = "HOU @ DAL",
                homeTeam = TeamCompetitor(name = "Dallas Cowboys", abbreviation = "DAL", score = "20"),
                awayTeam = TeamCompetitor(name = "Houston Texans", abbreviation = "HOU", score = "24"),
                statusName = "STATUS_FINAL",
                statusDetail = "Final",
                isLive = false,
                isCompleted = true,
                startTs = 1_791_765_000L, // 2026-10-12T00:30:00Z -> 2026-10-11 in EDT
            )
            val replayEastern = SportsReplayEntity(
                replayId = "rep_edt",
                sourceId = "src_1",
                categoryName = "NFL Replays",
                title = "NFL 2026-10-11 Houston Texans at Dallas Cowboys",
                streamRef = "https://cdn.example.com/edt.mp4",
                normBlob = com.dialbird.app.data.mapping.SmartChannelMapper.normalizeSearchBlob(
                    "NFL 2026-10-11 Houston Texans at Dallas Cowboys",
                ),
            )
            val replayTokyo = SportsReplayEntity(
                replayId = "rep_jst",
                sourceId = "src_1",
                categoryName = "NFL Replays",
                title = "NFL 2026-10-12 Houston Texans at Dallas Cowboys",
                streamRef = "https://cdn.example.com/jst.mp4",
                normBlob = com.dialbird.app.data.mapping.SmartChannelMapper.normalizeSearchBlob(
                    "NFL 2026-10-12 Houston Texans at Dallas Cowboys",
                ),
            )
            val matcher = SportsChannelMatcher(myTeams = emptyList(), dmaDirectory = emptyMap())
            val index = SportsChannelMatcher.CatalogIndex(
                channels = emptyList(),
                sourcesById = emptyMap(),
                epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(),
                replays = listOf(replayTokyo, replayEastern),
            )
            val matched = matcher.matchFeeds(game = game, index = index)
            assertEquals("rep_edt", matched.matchedReplay?.replayId)
            val stale = replayEastern.copy(title = "NFL 2026-09-11 Houston Texans at Dallas Cowboys", addedEpochSec = 0)
            val staleIndex = SportsChannelMatcher.CatalogIndex(
                channels = emptyList(), sourcesById = emptyMap(), epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(), replays = listOf(stale),
            )
            assertNull(matcher.matchFeeds(game, staleIndex).matchedReplay)
        } finally {
            JavaTimeZone.setDefault(prevTz)
        }
    }

    // ==================== P17: TitleOptimizer memoization & invalidation ====================

    @Test
    fun p17_titleOptimizerMemoizesCompiledInstanceAndInvalidatesOnConfigChange() {
        val cfg1 = TitleOptimizerConfig(enabled = true, stripCountryPrefixes = true, words = listOf("FHD", "4K"))
        val cfg1Dup = TitleOptimizerConfig(enabled = true, stripCountryPrefixes = true, words = listOf(" fhd ", "4k"))
        val cfg2 = TitleOptimizerConfig(enabled = true, stripCountryPrefixes = false, words = listOf("FHD"))

        val c1 = TitleOptimizer.compile(cfg1)
        val c1Again = TitleOptimizer.compile(cfg1Dup)
        assertSame(c1, c1Again)
        assertEquals("ESPN", c1.clean("US: ESPN FHD 4K"))
        assertEquals("ESPN", c1.clean("US: ESPN FHD 4K")) // cache hit

        val c2 = TitleOptimizer.compile(cfg2)
        assertNotSame(c1, c2)
        assertEquals("US: ESPN 4K", c2.clean("US: ESPN FHD 4K"))
    }

    // ==================== P46 / P55: Scoped EPG FTS4 refresh + SQLite integrity-check ====================

    @Test
    fun p46_scopedEpgFtsRefreshUpdatesSmallSourceAndPassesSqliteIntegrityCheck() = runBlocking {
        val db = newInMemoryDb()
        try {
            val epgDao = db.epgProgramDao()
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src_big",
                    name = "Big Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = "RAW_PROVIDER_SMART_FILTER",
                    enabled = true,
                ),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src_small",
                    name = "Small Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = "RAW_PROVIDER_SMART_FILTER",
                    enabled = true,
                ),
            )
            val nowSec = 1_800_000_000L
            // Seed 20 rows for src_big and 2 rows for src_small (src_small is 2/22 = 9% <= 35%)
            val bigRows = (1..20).map { i ->
                EpgProgramEntity(
                    sourceId = "src_big",
                    tvgIdLower = "big.$i",
                    startEpochSec = nowSec + i * 3600L,
                    endEpochSec = nowSec + (i + 1) * 3600L,
                    title = "BigSourceShow$i",
                    description = "KeepMeIntact",
                )
            }
            val smallOldRows = listOf(
                EpgProgramEntity(
                    sourceId = "src_small",
                    tvgIdLower = "small.1",
                    startEpochSec = nowSec + 3600L,
                    endEpochSec = nowSec + 7200L,
                    title = "StaleAlphaProgram",
                ),
                EpgProgramEntity(
                    sourceId = "src_small",
                    tvgIdLower = "small.2",
                    startEpochSec = nowSec + 7200L,
                    endEpochSec = nowSec + 10_800L,
                    title = "StaleBetaProgram",
                ),
            )
            epgDao.insertBatch(bigRows + smallOldRows)

            // Perform scoped FTS refresh for src_small
            db.runWithScopedEpgFtsRefresh("src_small") {
                epgDao.deleteBySource("src_small")
                epgDao.insertBatch(
                    listOf(
                        EpgProgramEntity(
                            sourceId = "src_small",
                            tvgIdLower = "small.1",
                            startEpochSec = nowSec + 3600L,
                            endEpochSec = nowSec + 7200L,
                            title = "FreshGammaProgram",
                        ),
                    ),
                )
            }

            // SQLite FTS4 integrity-check must succeed cleanly (throws if index diverges from content table)
            db.useReaderConnection { conn ->
                conn.usePrepared("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('integrity-check')") { stmt ->
                    stmt.step()
                }
            }

            // Old src_small terms gone, new src_small term found, src_big preserved
            assertTrue(epgDao.searchProgramsForAutoDvrFts("StaleAlphaProgram", nowSec, nowSec + 100_000L, 10).isEmpty())
            val freshHits = epgDao.searchProgramsForAutoDvrFts("FreshGammaProgram", nowSec, nowSec + 100_000L, 10)
            assertEquals(1, freshHits.size)
            val bigHits = epgDao.searchProgramsForAutoDvrFts("KeepMeIntact", nowSec, nowSec + 100_000L, 30)
            assertEquals(20, bigHits.size)
        } finally {
            db.close()
        }
    }

    // ==================== P52: Chunked + gzip streaming JSON response ====================

    @Test
    fun p52_writeChunkedJsonResponseProducesValidPlainAndGzipChunkedFrames() {
        val sampleJson = """{"ok":true,"count":42,"label":"Dialbird Catalog"}"""

        // Plain chunked
        val plainOut = ByteArrayOutputStream()
        LanHttpFrameParser.writeChunkedJsonResponse(plainOut, status = 200, gzip = false) { stream ->
            stream.write(sampleJson.toByteArray(Charsets.UTF_8))
        }
        val plainRaw = plainOut.toByteArray()
        val (plainHead, plainBody) = splitHttpAndDechunk(plainRaw)
        assertTrue(plainHead.contains("HTTP/1.1 200 OK"))
        assertTrue(plainHead.contains("Transfer-Encoding: chunked"))
        assertFalse(plainHead.contains("Content-Encoding: gzip"))
        assertEquals(sampleJson, String(plainBody, Charsets.UTF_8))

        // Gzip chunked
        val gzOut = ByteArrayOutputStream()
        LanHttpFrameParser.writeChunkedJsonResponse(gzOut, status = 200, gzip = true) { stream ->
            stream.write(sampleJson.toByteArray(Charsets.UTF_8))
        }
        val (gzHead, gzBody) = splitHttpAndDechunk(gzOut.toByteArray())
        assertTrue(gzHead.contains("Content-Encoding: gzip"))
        assertTrue(gzHead.contains("Transfer-Encoding: chunked"))
        val unzipped = GZIPInputStream(ByteArrayInputStream(gzBody)).readBytes().toString(Charsets.UTF_8)
        val parsed = Json.parseToJsonElement(unzipped).jsonObject
        assertEquals("42", parsed["count"]!!.jsonPrimitive.content)
    }

    private fun splitHttpAndDechunk(raw: ByteArray): Pair<String, ByteArray> {
        val sep = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        var splitIdx = -1
        for (i in 0..(raw.size - sep.size)) {
            if (raw[i] == sep[0] && raw[i + 1] == sep[1] && raw[i + 2] == sep[2] && raw[i + 3] == sep[3]) {
                splitIdx = i
                break
            }
        }
        assertTrue("HTTP header separator not found", splitIdx >= 0)
        val head = String(raw, 0, splitIdx, Charsets.US_ASCII)
        val bodyBytes = raw.copyOfRange(splitIdx + 4, raw.size)
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < bodyBytes.size) {
            var lineEnd = pos
            while (lineEnd + 1 < bodyBytes.size && !(bodyBytes[lineEnd] == '\r'.code.toByte() && bodyBytes[lineEnd + 1] == '\n'.code.toByte())) {
                lineEnd++
            }
            val sizeHex = String(bodyBytes, pos, lineEnd - pos, Charsets.US_ASCII).trim()
            val chunkLen = sizeHex.toInt(16)
            pos = lineEnd + 2
            if (chunkLen == 0) break
            out.write(bodyBytes, pos, chunkLen)
            pos += chunkLen + 2
        }
        return head to out.toByteArray()
    }

    // ==================== P53 / P54: EspnClient @Serializable DTO scoreboard parsing ====================

    @Test
    fun p53_espnClientParsesScoreboardViaSerializableDtoPath() {
        val raw = """
            {
              "events": [
                {
                  "id": "401671701",
                  "date": "2026-10-12T00:20Z",
                  "name": "Houston Texans at Kansas City Chiefs",
                  "shortName": "HOU @ KC",
                  "competitions": [
                    {
                      "competitors": [
                        {
                          "homeAway": "home",
                          "score": "17",
                          "team": {
                            "displayName": "Kansas City Chiefs",
                            "abbreviation": "KC",
                            "logo": "https://a.espncdn.com/kc.png"
                          }
                        },
                        {
                          "homeAway": "away",
                          "score": "24",
                          "team": {
                            "displayName": "Houston Texans",
                            "abbreviation": "HOU",
                            "logo": "https://a.espncdn.com/hou.png"
                          }
                        }
                      ],
                      "broadcasts": [
                        { "names": ["NBC", "Peacock"] }
                      ],
                      "status": {
                        "type": {
                          "name": "STATUS_IN_PROGRESS",
                          "state": "in",
                          "completed": false,
                          "shortDetail": "Q4 2:00"
                        },
                        "period": 4
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = EspnClient().parseScoreboardJson(
            rawJson = raw,
            leagueKey = "nfl",
            leagueLabel = "NFL",
            myTeams = emptyList(),
        )
        assertEquals(1, parsed.size)
        val ev = parsed.single()
        assertEquals("nfl_401671701", ev.gameId)
        assertEquals("Houston Texans at Kansas City Chiefs", ev.title)
        assertEquals("KC", ev.homeTeam.abbreviation)
        assertEquals("17", ev.homeTeam.score)
        assertEquals("HOU", ev.awayTeam.abbreviation)
        assertEquals("24", ev.awayTeam.score)
        assertEquals("STATUS_IN_PROGRESS", ev.statusName)
        assertEquals("Q4 2:00", ev.statusDetail)
        assertTrue(ev.isLive)
        assertTrue(ev.broadcastNetworks.contains("NBC"))
        assertTrue(ev.startTs > 0L)
    }
}
