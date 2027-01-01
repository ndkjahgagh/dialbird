package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexTranscodeRequest
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexTranscodeDecision
import com.dialbird.app.plex.PlexTranscodeDownloader
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave4BPlexProtocolTest {

    @After
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun createTempDb(): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory("dialbird-wave4b-data-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when {
            hostname.startsWith("192-168-0-50.") -> listOf(InetAddress.getByName("192.168.0.50"))
            hostname == "evil.example.com" -> listOf(InetAddress.getByName("203.0.113.99"))
            else -> listOf(InetAddress.getByName("203.0.113.20"))
        }
    }

    @Test
    fun directPlayHttpMkvCapabilitiesAndDecisionPreFlightFallbacks() = runTest {
        val directPlayDecisionUrl = URLDecoder.decode(
            PlexClient.buildTranscodeDecisionUrl(
                PlexTranscodeRequest(
                    baseUrl = "http://192.168.0.50:32400",
                    clientIdentifier = "cid-1",
                    sessionIdentifier = "sess-dp-1",
                    ratingKey = "42",
                    directPlay = true,
                    directStream = false,
                    controlledTranscode = false,
                    location = "lan",
                ),
                token = "tok-1",
            ),
            "UTF-8",
        )
        assertTrue("protocol=http" in directPlayDecisionUrl)
        assertTrue("container=mkv,mp4,mpegts,mov,avi" in directPlayDecisionUrl)
        assertTrue("audioCodec=aac,ac3,eac3,truehd,dca,flac,alac,opus,vorbis,mp3,mp2,pcm" in directPlayDecisionUrl)
        assertTrue("smpte2084" in directPlayDecisionUrl)
        assertTrue("arib-std-b67" in directPlayDecisionUrl)
        assertTrue("video.DOVIProfile" in directPlayDecisionUrl)

        // parseTranscodeDecisionResponse handles MediaContainer.Media.Part directly and generalDecisionCode=1000
        val topMediaDirectPlay = PlexClient.parseTranscodeDecisionResponse(
            """{"MediaContainer":{
                "generalDecisionCode":1000,
                "generalDecisionText":"Direct play OK",
                "Media":[{"container":"mkv","bitrate":42000,"Part":[{"key":"/library/parts/9/file.mkv","decision":"directplay"}]}]
            }}""",
        )
        assertEquals(1000, topMediaDirectPlay.generalDecisionCode)
        assertEquals("copy", topMediaDirectPlay.videoDecision)
        assertEquals("copy", topMediaDirectPlay.audioDecision)
        assertEquals("mkv", topMediaDirectPlay.container)
        assertEquals("/library/parts/9/file.mkv", topMediaDirectPlay.directPlayUrl)

        // Omitted optional fields still parse safely without crashing
        val minimalDecision = PlexClient.parseTranscodeDecisionResponse("""{"MediaContainer":{"size":0}}""")
        assertEquals(0, minimalDecision.generalDecisionCode)
        assertEquals("", minimalDecision.videoDecision)
        assertEquals("none", minimalDecision.subtitleDecision)

        // Planner wires /decision pre-flight before CONTROLLED_TRANSCODE and falls back safely on HTTP error
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct",
            serverAccessToken = "srv-tok",
            clientIdentifier = "cid-4b",
            transcodeMaxBitrateKbps = 8_000,
        )
        val item = PlexMediaItem(
            ratingKey = "42",
            key = "/library/metadata/42",
            type = "movie",
            title = "MKV Movie",
            media = listOf(
                PlexMediaVersion(
                    id = 1L,
                    bitrateKbps = 15_000,
                    container = "mkv",
                    parts = listOf(
                        PlexMediaPart(
                            id = 900L,
                            key = "/library/parts/900/file.mkv",
                            container = "mkv",
                        ),
                    ),
                ),
            ),
        )
        val lanRoute = PlexEndpointProbeResult(
            baseUrl = "http://192.168.0.50:32400",
            tier = PlexRouteTier.LAN_HTTP,
            machineIdentifier = "mach-1",
        )

        val decisionUrls = CopyOnWriteArrayList<String>()
        var failDecision = false
        var decisionResponse = PlexTranscodeDecision(
            generalDecisionCode = 1001,
            videoDecision = "transcode",
            audioDecision = "copy",
            container = "mpegts",
            bitrateKbps = 7_500,
        )
        val planner = PlexPlaybackPlanner { url, _, _ ->
            decisionUrls.add(url)
            if (failDecision) throw IOException("PMS HTTP 500")
            decisionResponse
        }

        // CONTROLLED_TRANSCODE invokes /decision pre-flight and honors decision metadata
        val txPlan = planner.planPlayback(cfg, item, route = lanRoute, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
        assertTrue(txPlan.isTranscode)
        assertEquals(1, decisionUrls.size)
        assertTrue("/video/:/transcode/universal/decision" in decisionUrls.single())
        assertEquals(7_500, txPlan.bitrateKbps)
        assertEquals("mpegts", txPlan.container)

        // CONTROLLED_TRANSCODE fails closed if /decision returns HTTP error (no unregistered start.m3u8 session)
        decisionUrls.clear()
        failDecision = true
        assertFailsWith<IOException> {
            planner.planPlayback(cfg, item, route = lanRoute, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE)
        }
        assertEquals(1, decisionUrls.size)

        // AUTO over HTTP direct play invokes /decision with http/mkv profile and direct-plays when generalDecisionCode=1000
        decisionUrls.clear()
        failDecision = false
        decisionResponse = PlexTranscodeDecision(generalDecisionCode = 1000, videoDecision = "copy", audioDecision = "copy", container = "mkv")
        val autoDpPlan = planner.planPlayback(cfg, item, route = lanRoute, modeOverride = PlexPlaybackMode.AUTO)
        assertTrue(autoDpPlan.isDirectPlay)
        assertEquals(1, decisionUrls.size)
        val decodedDpDecision = URLDecoder.decode(decisionUrls.single(), "UTF-8")
        assertTrue("protocol=http" in decodedDpDecision)
        assertTrue("container=mkv,mp4,mpegts,mov,avi" in decodedDpDecision)

        // AUTO falls back safely to Direct Play if /decision fails with HTTP error
        decisionUrls.clear()
        failDecision = true
        val autoErrFallbackPlan = planner.planPlayback(cfg, item, route = lanRoute, modeOverride = PlexPlaybackMode.AUTO)
        assertTrue(autoErrFallbackPlan.isDirectPlay)

        // AUTO falls back from HTTP direct play -> Direct Stream if PMS rejects direct play (1001) but allows video copy
        decisionUrls.clear()
        failDecision = false
        val sequenceResponses = ArrayDeque(
            listOf(
                PlexTranscodeDecision(generalDecisionCode = 1001, videoDecision = "copy", audioDecision = "transcode"),
                PlexTranscodeDecision(generalDecisionCode = 1001, videoDecision = "copy", audioDecision = "transcode", container = "mpegts"),
            ),
        )
        val seqPlanner = PlexPlaybackPlanner { url, _, _ ->
            decisionUrls.add(url)
            sequenceResponses.removeFirst()
        }
        val autoDsPlan = seqPlanner.planPlayback(cfg, item, route = lanRoute, modeOverride = PlexPlaybackMode.AUTO)
        assertTrue(autoDsPlan.isDirectStream)
        assertEquals(2, decisionUrls.size)
    }

    @Test
    fun growingHlsPollsUntilEndListPreservesWave3AGuardsAndBoundsStalls() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
        val token = "tok-growing-hls-secret"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = token,
            clientIdentifier = "cid-hls",
            serverMachineId = "mach-hls",
            wanBaseUrls = listOf(baseUrl),
        )
        val item = PlexMediaItem(
            ratingKey = "991",
            key = "/library/metadata/991",
            type = "movie",
            title = "Growing HLS Film",
            media = listOf(
                PlexMediaVersion(
                    container = "mkv",
                    parts = listOf(PlexMediaPart(id = 11L, key = "/library/parts/11/file.mkv", container = "mkv")),
                ),
            ),
        )

        val stopSessions = CopyOnWriteArrayList<String>()
        val pollCount = AtomicInteger(0)
        val injectEvilOnPoll = AtomicInteger(0)
        val malformedSegment = AtomicInteger(0)

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    "/video/:/transcode/universal/start.m3u8" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000\nsession/sess-grow/base/index.m3u8"
                                .toResponseBody("application/vnd.apple.mpegurl".toMediaType()),
                        )
                        .build()
                    "/session/sess-grow/base/index.m3u8" in url -> {
                        val iteration = pollCount.incrementAndGet()
                        val body = if (malformedSegment.get() == 3 && iteration >= 3) {
                            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.0,\nseg1.m4s\n#EXTINF:4.0,\nseg2.m4s\n#EXT-X-ENDLIST"
                        } else if (injectEvilOnPoll.get() > 0 && iteration >= 2) {
                            "#EXTM3U\n#EXTINF:4.0,\nseg0.m4s\n#EXTINF:4.0,\nhttps://evil.example.com/seg1.m4s\n#EXT-X-ENDLIST"
                        } else {
                            when (iteration) {
                                1 -> "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n" // Not yet produced any media segments
                                2 -> "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.0,\nseg0.m4s\n#EXTINF:4.0,\nseg1.m4s\n"
                                3 -> "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.0,\nseg0.m4s\n#EXTINF:4.0,\nseg1.m4s\n" // Transient plateau without ENDLIST
                                else -> "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4.0,\nseg0.m4s\n#EXTINF:4.0,\nseg1.m4s\n#EXTINF:4.0,\nseg2.m4s\n#EXT-X-ENDLIST\n"
                            }
                        }
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                            .build()
                    }
                    "/session/sess-grow/base/init.mp4" in url -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("INIT_".encodeToByteArray().toResponseBody("video/mp4".toMediaType())).build()
                    "/session/sess-grow/base/seg0.m4s" in url -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(if (malformedSegment.get() == 2) 206 else 200).message("OK")
                        .body((if (malformedSegment.get() == 1) "" else "S0_").encodeToByteArray().toResponseBody("video/iso.segment".toMediaType())).build()
                    "/session/sess-grow/base/seg1.m4s" in url -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("S1_".encodeToByteArray().toResponseBody("video/iso.segment".toMediaType())).build()
                    "/session/sess-grow/base/seg2.m4s" in url -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("S2".encodeToByteArray().toResponseBody("video/iso.segment".toMediaType())).build()
                    "/video/:/transcode/universal/stop" in url -> {
                        stopSessions.add(url)
                        Response.Builder()
                            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("{}".toResponseBody("application/json".toMediaType())).build()
                    }
                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body(ByteArray(0).toResponseBody(null)).build()
                }
            }
            .build()

        try {
            val plexClient = PlexClient(IptvHttpClient(okClient))
            val recordedDelays = CopyOnWriteArrayList<Long>()
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                initialPollDelayMs = 10L,
                maxPollDelayMs = 40L,
                maxStallPolls = 5,
                maxPlaylistWaitMs = 60_000L,
                sleeper = { ms -> recordedDelays.add(ms) },
            )
            downloader.enqueue(
                downloadId = "grow_ok",
                item = item,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                baseUrl = baseUrl,
                token = token,
            )
            val completed = downloader.downloadTranscoded(
                downloadId = "grow_ok",
                item = item,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                sessionIdentifier = "sess-grow-ok",
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, completed.status)
            assertEquals("INIT_S0_S1_S2", File(completed.localPath).readText())
            assertEquals(4, pollCount.get())
            assertTrue(recordedDelays.isNotEmpty())
            assertTrue(stopSessions.any { "session=sess-grow-ok" in it })

            // A bodyless segment, a partial response and a shifted window all fail closed.
            for (case in 1..3) {
                pollCount.set(0)
                malformedSegment.set(case)
                val id = "invalid-segment-$case"
                val badItem = item.copy(ratingKey = "995$case")
                downloader.enqueue(id, item = badItem, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = baseUrl, token = token)
                val result = downloader.downloadTranscoded(
                    downloadId = id, item = badItem, mode = PlexDownloadMode.TRANSCODED_720P_4M,
                    config = cfg, baseUrl = baseUrl, routeTier = PlexRouteTier.WAN, sessionIdentifier = id,
                )
                assertEquals(VodDownloadEntity.STATUS_FAILED, result.status)
            }
            malformedSegment.set(0)
            // Wave 3A guard: cross-origin segment appearing on a later poll fails closed immediately
            pollCount.set(0)
            injectEvilOnPoll.set(1)
            val evilItem = item.copy(ratingKey = "992")
            downloader.enqueue("grow_evil", item = evilItem, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = baseUrl, token = token)
            val evilRes = downloader.downloadTranscoded(
                downloadId = "grow_evil",
                item = evilItem,
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                sessionIdentifier = "sess-grow-evil",
            )
            assertEquals(VodDownloadEntity.STATUS_FAILED, evilRes.status)
            assertTrue("Blocked" in evilRes.errorDetail)
            assertFalse(token in evilRes.errorDetail)

            // Bounded stall & cancellation during growing-HLS polling
            val neverEndsItem = item.copy(ratingKey = "993")
            val stallDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                textFetcher = { _, _, _ -> "#EXTM3U\n#EXTINF:4.0,\nsession/sess-grow/base/seg0.m4s\n" },
                initialPollDelayMs = 5L,
                maxPollDelayMs = 10L,
                maxStallPolls = 2,
                maxPlaylistWaitMs = 60_000L,
                sleeper = { _ -> },
            )
            stallDownloader.enqueue("grow_stall", item = neverEndsItem, mode = PlexDownloadMode.TRANSCODED_480P_2M, baseUrl = baseUrl, token = token)
            val stalled = stallDownloader.downloadTranscoded(
                downloadId = "grow_stall",
                item = neverEndsItem,
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                sessionIdentifier = "sess-grow-stall",
            )
            assertEquals(VodDownloadEntity.STATUS_FAILED, stalled.status)
            assertTrue("ENDLIST" in stalled.errorDetail || "stalled" in stalled.errorDetail)
            assertTrue(stopSessions.any { "session=sess-grow-stall" in it })

            // Cancellation stops transcode session even while polling growing playlist
            val pollSleeping = CompletableDeferred<Unit>()
            val cancelDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                textFetcher = { _, _, _ -> "#EXTM3U\n#EXTINF:4.0,\nsession/sess-grow/base/seg0.m4s\n" },
                initialPollDelayMs = 5_000L,
                maxPollDelayMs = 5_000L,
                maxStallPolls = 10,
                sleeper = { ms ->
                    pollSleeping.complete(Unit)
                    delay(ms)
                },
            )
            val cancelItem = item.copy(ratingKey = "994")
            cancelDownloader.enqueue("grow_cancel", item = cancelItem, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = baseUrl, token = token)
            val job = launch {
                cancelDownloader.downloadTranscoded(
                    downloadId = "grow_cancel",
                    item = cancelItem,
                    mode = PlexDownloadMode.TRANSCODED_720P_4M,
                    config = cfg,
                    baseUrl = baseUrl,
                    routeTier = PlexRouteTier.WAN,
                    sessionIdentifier = "sess-grow-cancel",
                )
            }
            pollSleeping.await()
            cancelDownloader.cancel("grow_cancel")
            job.join()
            assertTrue(stopSessions.any { "session=sess-grow-cancel" in it })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun outboxSyncerFiltersStrictlyByServerMachineIdDeduplicatesByRevisionAndProtectsNewerState() = runTest {
        val (db, dir) = createTempDb()
        val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
        val timelineRequests = CopyOnWriteArrayList<String>()
        val scrobbleRequests = CopyOnWriteArrayList<String>()
        val serverViewOffsets = HashMap<String, Long>()
        val serverViewCounts = HashMap<String, Int>()

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val body = when {
                    "/library/metadata/" in url -> {
                        val key = url.substringAfter("/library/metadata/").substringBefore("?")
                        val offset = serverViewOffsets[key] ?: 0L
                        val vc = serverViewCounts[key] ?: 0
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"$key","key":"/library/metadata/$key","type":"movie","title":"Item $key","viewOffset":$offset,"viewCount":$vc}]}}"""
                    }
                    "/:/timeline" in url -> {
                        timelineRequests.add(url)
                        """{"MediaContainer":{"size":0}}"""
                    }
                    "/:/scrobble" in url -> {
                        scrobbleRequests.add(url)
                        """{"MediaContainer":{"size":0}}"""
                    }
                    else -> """{"MediaContainer":{}}"""
                }
                Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
            .build()

        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val plexClient = PlexClient(IptvHttpClient(okClient))
            val now = AtomicLong(10_000L)

            // Seed entries across Server A ("srv-A"), blank server (""), and Server B ("srv-B")
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-A",
                    ratingKey = "101",
                    positionMs = 300_000L,
                    durationMs = 1_000_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "",
                    ratingKey = "102",
                    positionMs = 400_000L,
                    durationMs = 1_000_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 1_500L,
                ),
            )
            // Duplicate ratingKey across two profiles on Server B -> newer revision (2_500L) wins, watched preserved
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof-1",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-B",
                    ratingKey = "200",
                    positionMs = 950_000L,
                    durationMs = 1_000_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 2_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "prof-2",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-B",
                    ratingKey = "200",
                    positionMs = 150_000L,
                    durationMs = 1_000_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 2_500L,
                ),
            )
            // Server B item where server already has newer partial progress (600s > 100s) -> must NOT regress server
            serverViewOffsets["201"] = 600_000L
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "srv-B",
                    ratingKey = "201",
                    positionMs = 100_000L,
                    durationMs = 1_000_000L,
                    markedWatched = false,
                    updatedAtEpochMs = 3_000L,
                ),
            )

            // Blank serverMachineId config MUST fail closed (0 flushed)
            val blankCfg = PlexConfig(enabled = true, accountToken = "acct", serverAccessToken = "tok-b", serverMachineId = "")
            assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, plexClient, blankCfg, baseUrl, "Android", { now.get() }))
            assertTrue(timelineRequests.isEmpty())

            // Flush for Server B ("srv-B")
            val cfgB = PlexConfig(
                enabled = true,
                accountToken = "acct",
                serverAccessToken = "tok-b",
                serverMachineId = "srv-B",
                clientIdentifier = "cid-b",
                ownerUserUuid = "u-admin",
            )
            val flushedB = PlexOfflineOutboxSyncer.flushPending(db, plexClient, cfgB, baseUrl, "Android", { now.get() })
            assertEquals(2, flushedB) // ratingKey 200 (deduped group) + ratingKey 201 (conflict-resolved)

            // Server A ("srv-A") and blank ("") MUST NEVER have been replayed against Server B!
            assertTrue(timelineRequests.none { "ratingKey=101" in it || "ratingKey=102" in it })
            // Server B ratingKey=200 replayed once with the newer revision (time=150000) without applying the older completion to the rewatch.
            assertEquals(1, timelineRequests.count { "ratingKey=200" in it })
            assertTrue(timelineRequests.single { "ratingKey=200" in it }.contains("time=150000"))
            assertEquals(0, scrobbleRequests.count { "key=200" in it })
            // ratingKey=201 had newer server offset (600s > 100s) -> skipped timeline overwrite and marked synced
            assertTrue(timelineRequests.none { "ratingKey=201" in it })
            assertTrue(dao.getPending().filter { it.serverMachineId == "srv-B" }.isEmpty())
            assertEquals(1, dao.getPending().filter { it.serverMachineId == "srv-A" }.size)

            // upsertIfNewer rejects stale writes and markSyncedIfRevisionMatches protects newer local mutations
            assertFalse(
                dao.upsertIfNewer(
                    PlexOfflineProgressOutboxEntity(
                        profileId = "default",
                        plexUserUuid = "u-admin",
                        serverMachineId = "srv-A",
                        ratingKey = "101",
                        positionMs = 50_000L,
                        durationMs = 1_000_000L,
                        markedWatched = false,
                        updatedAtEpochMs = 900L,
                    ),
                ),
            )
            assertEquals(300_000L, dao.getByKey("default", "u-admin", "srv-A", "101")?.positionMs)

            // markSyncedIfRevisionMatches with outdated expectedUpdatedAtEpochMs or expectedQueueRevision leaves newer row pending!
            assertEquals(0, dao.markSyncedIfRevisionMatches("default", "u-admin", "srv-A", "101", 999L, 0L, 20_000L))
            assertEquals(0, dao.markSyncedIfRevisionMatches("default", "u-admin", "srv-A", "101", 1_000L, 99L, 20_000L))
            assertNotNull(dao.getPending().filter { it.serverMachineId == "srv-A" }.singleOrNull())
            assertEquals(1, dao.markSyncedIfRevisionMatches("default", "u-admin", "srv-A", "101", 1_000L, 0L, 20_000L))
            assertTrue(dao.getPending().filter { it.serverMachineId == "srv-A" }.isEmpty())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
