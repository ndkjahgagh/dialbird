package com.dialbird.app

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.plex.BoundedSseLine
import com.dialbird.app.plex.PlexActivityEvents
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexHttpException
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDecision
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.plex.fetchWatchHistory
import com.dialbird.app.plex.parseOwnedPlexServerIds
import com.dialbird.app.plex.readBoundedSseLine
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlexJellyfinRemediationTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @After
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun createTempDb(prefix: String = "dialbird-pj-remed-"): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory(prefix).toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun fakePublicDns(
        lanHosts: Set<String> = emptySet(),
    ): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when {
            hostname in lanHosts || hostname.startsWith("192-168-0-50.") ->
                listOf(InetAddress.getByName("192.168.0.50"))
            else -> listOf(InetAddress.getByName("203.0.113.42"))
        }
    }

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    // =========================================================================
    // P0-04: JellyfinClient.fetchHomeFeedAsync per-view tagging & filtering
    // =========================================================================

    @Test
    fun p0_04_jellyfinHomeFeedPerViewTaggingAndRestrictedViewFiltering() = runTest {
        val seenUrls = CopyOnWriteArrayList<String>()
        var singleViewMode = false
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                seenUrls.add(url)
                val parentId = req.url.queryParameter("ParentId")
                val body = when {
                    req.url.encodedPath.endsWith("/Views") -> if (singleViewMode) {
                        """{"Items":[{"Id":"v-kids","Name":"Kids","CollectionType":"movies"}]}"""
                    } else {
                        """{"Items":[
                            {"Id":"v-kids","Name":"Kids","CollectionType":"movies"},
                            {"Id":"v-adult","Name":"Adult","CollectionType":"movies"}
                        ]}"""
                    }
                    req.url.encodedPath.endsWith("/Items/Latest") -> when {
                        parentId == "v-kids" || (parentId == null && singleViewMode) ->
                            """[{"Id":"k-lat","Name":"Kids Latest","Type":"Movie"}]"""
                        parentId == "v-adult" ->
                            """[{"Id":"a-lat","Name":"Adult Latest","Type":"Movie"}]"""
                        else ->
                            """[{"Id":"k-lat","Name":"Kids Latest","Type":"Movie"},{"Id":"a-lat","Name":"Adult Latest","Type":"Movie"}]"""
                    }
                    req.url.encodedPath.endsWith("/Shows/NextUp") -> when {
                        parentId == "v-kids" || (parentId == null && singleViewMode) ->
                            """{"Items":[{"Id":"k-next","Name":"Kids Ep","Type":"Episode"}]}"""
                        parentId == "v-adult" ->
                            """{"Items":[{"Id":"a-next","Name":"Adult Ep","Type":"Episode"}]}"""
                        else ->
                            """{"Items":[{"Id":"k-next","Name":"Kids Ep","Type":"Episode"},{"Id":"a-next","Name":"Adult Ep","Type":"Episode"}]}"""
                    }
                    else -> when {
                        parentId == "v-kids" || (parentId == null && singleViewMode) ->
                            """{"Items":[{"Id":"k-res","Name":"Kids Resume","Type":"Movie"}]}"""
                        parentId == "v-adult" ->
                            """{"Items":[{"Id":"a-res","Name":"Adult Resume","Type":"Movie"}]}"""
                        else ->
                            """{"Items":[{"Id":"k-res","Name":"Kids Resume","Type":"Movie"},{"Id":"a-res","Name":"Adult Resume","Type":"Movie"}]}"""
                    }
                }
                jsonResponse(req, 200, body)
            }
            .build()

        val client = JellyfinClient(IptvHttpClient(okClient))
        val cfg = JellyfinConfig(enabled = true, serverUrl = "https://jf.example.com", userId = "u1", accessToken = "tok1", deviceId = "dev1")

        // 1. Restricted views: queries ONLY allowed view via ParentId, never adult view or unfiltered rails
        seenUrls.clear()
        val restricted = client.fetchHomeFeedAsync(
            config = cfg,
            allowedViewPredicate = { it.name != "Adult" },
            tagMultiViewHomeItems = true,
        )
        assertEquals(listOf("Kids"), restricted.views.map { it.name })
        assertEquals(listOf("k-res" to "Kids"), restricted.resumeItems.map { it.id to it.libraryViewName })
        assertEquals(listOf("k-next" to "Kids"), restricted.nextUpItems.map { it.id to it.libraryViewName })
        assertEquals(listOf("k-lat" to "Kids"), restricted.latestItems.map { it.id to it.libraryViewName })
        val railUrls = seenUrls.filter { !it.contains("/Views") }
        assertTrue(railUrls.isNotEmpty())
        assertTrue(railUrls.all { "ParentId=v-kids" in it })
        assertTrue(railUrls.none { "ParentId=v-adult" in it })

        // 2. Unfiltered multi-view with tagMultiViewHomeItems=true: queries per view so Adult is NEVER mis-tagged as Kids!
        seenUrls.clear()
        val taggedMulti = client.fetchHomeFeedAsync(
            config = cfg,
            allowedViewPredicate = { true },
            tagMultiViewHomeItems = true,
        )
        assertEquals(
            mapOf("k-res" to "Kids", "a-res" to "Adult"),
            taggedMulti.resumeItems.associate { it.id to it.libraryViewName },
        )
        assertEquals(
            mapOf("k-next" to "Kids", "a-next" to "Adult"),
            taggedMulti.nextUpItems.associate { it.id to it.libraryViewName },
        )
        assertEquals(
            mapOf("k-lat" to "Kids", "a-lat" to "Adult"),
            taggedMulti.latestItems.associate { it.id to it.libraryViewName },
        )

        // 3. Unfiltered multi-view with tagMultiViewHomeItems=false: leaves libraryViewName blank (never fabricates views[0].name)
        seenUrls.clear()
        val untaggedMulti = client.fetchHomeFeedAsync(
            config = cfg,
            allowedViewPredicate = { true },
            tagMultiViewHomeItems = false,
        )
        assertTrue(untaggedMulti.resumeItems.all { it.libraryViewName.isEmpty() })
        assertTrue(untaggedMulti.nextUpItems.all { it.libraryViewName.isEmpty() })
        assertTrue(untaggedMulti.latestItems.all { it.libraryViewName.isEmpty() })

        // 4. Single-view server stamps the lone view's name
        singleViewMode = true
        val singleView = client.fetchHomeFeedAsync(config = cfg)
        assertEquals(listOf("Kids"), singleView.resumeItems.map { it.libraryViewName })
    }

    // =========================================================================
    // P1-01: PlexTranscodeDownloader.enqueue preserves rating, section, and .ts
    // =========================================================================

    @Test
    fun p1_01_plexTranscodeDownloaderEnqueuePreservesRatingAndSectionAndUsesTsExtension() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        try {
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = PlexClient(IptvHttpClient()),
            )
            val episode = PlexMediaItem(
                ratingKey = "ep-1",
                key = "/library/metadata/ep-1",
                type = "episode",
                title = "Episode One",
                grandparentRatingKey = "show-1",
                grandparentTitle = "Prestige Drama",
                parentIndex = 1,
                index = 1,
                contentRating = "",
                librarySectionTitle = "",
            )

            // Explicit effectiveRating & effectiveSection override blank episode fields
            val explicit = downloader.enqueue(
                downloadId = "dl_explicit",
                item = episode,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                baseUrl = "https://203-0-113-42.abc.plex.direct:32400",
                token = "tok",
                effectiveSection = "Drama",
                effectiveRating = "TV-MA",
            )
            assertTrue(explicit.localPath.endsWith(".ts"))
            assertEquals("Drama", explicit.subtitle)
            val explicitEnv = OfflineDownloadMetadataCodec.decode(explicit.markersJson)
            assertEquals("TV-MA", explicitEnv.contentRating)
            assertTrue(explicitEnv.ratingKnown)

            // Rating already encoded inside incoming markersJson envelope is preserved when effectiveRating == null
            val preEncodedMarkers = OfflineDownloadMetadataCodec.encode(
                markersJsonOrEmpty = "[]",
                contentRating = "R",
                ratingKnown = true,
            )
            val inherited = downloader.enqueue(
                downloadId = "dl_inherited",
                item = episode.copy(ratingKey = "ep-2"),
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                baseUrl = "https://203-0-113-42.abc.plex.direct:32400",
                token = "tok",
                markersJson = preEncodedMarkers,
            )
            val inheritedEnv = OfflineDownloadMetadataCodec.decode(inherited.markersJson)
            assertEquals("R", inheritedEnv.contentRating)
            assertTrue(inheritedEnv.ratingKnown)

            // Unknown rating stays ratingKnown = false when absent from effectiveRating, item, and markersJson
            val unknown = downloader.enqueue(
                downloadId = "dl_unknown",
                item = episode.copy(ratingKey = "ep-3"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                baseUrl = "https://203-0-113-42.abc.plex.direct:32400",
                token = "tok",
            )
            val unknownEnv = OfflineDownloadMetadataCodec.decode(unknown.markersJson)
            assertEquals("", unknownEnv.contentRating)
            assertFalse(unknownEnv.ratingKnown)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // P1-06: PlexPlaybackPlanner omits X-Plex-Token from URLs by default
    // =========================================================================

    @Test
    fun p1_06_plexPlaybackPlannerOmitsTokenFromUrlsByDefaultAndAllowsOptIn() = runTest {
        val secretTok = "secret-plex-tok-p106"
        val cfg = PlexConfig(
            enabled = true,
            serverAccessToken = secretTok,
            clientIdentifier = "cid-p106",
            allowSmbDirectPath = true,
            smbPathMappings = listOf(PlexSmbPathMapping(serverPathPrefix = "/media", smbShare = "media")),
        )
        val part = PlexMediaPart(
            id = 55L,
            key = "/library/parts/55/file.mkv",
            file = "/media/Movies/Test.mkv",
            container = "mkv",
            streams = listOf(
                PlexMediaStream(id = 1L, streamType = 1, codec = "hevc"),
                PlexMediaStream(id = 2L, streamType = 2, codec = "aac"),
                PlexMediaStream(id = 3L, streamType = 3, codec = "srt", key = "/library/streams/3"),
            ),
        )
        val item = PlexMediaItem(
            ratingKey = "55",
            key = "/library/metadata/55",
            type = "movie",
            title = "Secret Token Test",
            media = listOf(PlexMediaVersion(id = 1L, bitrateKbps = 12_000, container = "mkv", parts = listOf(part))),
        )
        val smbRoute = PlexEndpointProbeResult(
            baseUrl = "http://192.168.0.50:32400",
            tier = PlexRouteTier.LAN_SMB,
            machineIdentifier = "mach-1",
            smbPath = "plexsmb://media/Movies/Test.mkv",
            smbShare = "media",
            smbRelativePath = "Movies/Test.mkv",
        )
        val seenDecisionUrls = mutableListOf<String>()
        val planner = PlexPlaybackPlanner { url, _, _ ->
            seenDecisionUrls.add(url)
            PlexTranscodeDecision(videoDecision = "copy", audioDecision = "copy", subtitleDecision = "none")
        }

        // Direct play default: no token in fallbackUrl or externalSubtitles; token sent in headers
        val dp = planner.planPlayback(cfg, item, route = smbRoute, modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY)
        assertEquals(secretTok, dp.headers["X-Plex-Token"])
        assertNotNull(dp.fallbackUrl)
        assertFalse("X-Plex-Token" in dp.fallbackUrl!!)
        assertFalse(secretTok in dp.fallbackUrl!!)
        assertTrue(dp.externalSubtitles.all { "X-Plex-Token" !in it.url && secretTok !in it.url })

        // Direct stream & controlled transcode default: no token in /decision, start.m3u8, or subtitle URLs
        for (mode in listOf(PlexPlaybackMode.FORCE_DIRECT_STREAM, PlexPlaybackMode.CONTROLLED_TRANSCODE)) {
            seenDecisionUrls.clear()
            val plan = planner.planPlayback(cfg, item, route = smbRoute, modeOverride = mode)
            assertEquals(secretTok, plan.headers["X-Plex-Token"])
            assertFalse("X-Plex-Token" in plan.primaryUrl)
            assertFalse(secretTok in plan.primaryUrl)
            assertEquals(1, seenDecisionUrls.size)
            assertFalse("X-Plex-Token" in seenDecisionUrls.single())
            assertFalse(secretTok in seenDecisionUrls.single())
            assertTrue(plan.externalSubtitles.all { "X-Plex-Token" !in it.url && secretTok !in it.url })
        }

        // Opt-in includeTokenInQuery = true appends token when explicitly required (e.g., Cast)
        val dpWithQuery = planner.planPlayback(
            cfg, item, route = smbRoute,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
            includeTokenInQuery = true,
        )
        assertTrue("X-Plex-Token=$secretTok" in dpWithQuery.fallbackUrl!!)
        assertTrue(dpWithQuery.externalSubtitles.all { "X-Plex-Token=$secretTok" in it.url })

        // PlexClient.buildDirectFileUrl with empty token still preserves ?download=1
        assertEquals(
            "http://192.168.0.50:32400/library/parts/55/file.mkv?download=1",
            PlexClient.buildDirectFileUrl("http://192.168.0.50:32400", "/library/parts/55/file.mkv", token = "", download = true),
        )
    }

    // =========================================================================
    // P1-31: PlexClient decision selected track, detailCache TTL, SHA-256 keys,
    //        and dynamic buildControlledTranscodeProfileExtra
    // =========================================================================

    @Test
    fun p1_31_plexClientDecisionSelectedTrackDetailCacheTtlSha256KeyAndDynamicTranscodeProfile() = runTest {
        // 1. parseTranscodeDecisionResponse prefers stream with decision/selected over unselected track #1
        val multiTrackDecision = PlexClient.parseTranscodeDecisionResponse(
            """{"MediaContainer":{
                "generalDecisionCode":1001,
                "Metadata":[{"Media":[{"container":"mpegts","bitrate":8000,"Part":[{"Stream":[
                    {"id":1,"streamType":1,"codec":"h264","decision":"transcode","selected":true},
                    {"id":2,"streamType":2,"codec":"aac"},
                    {"id":3,"streamType":2,"codec":"aac","decision":"copy","selected":true},
                    {"id":4,"streamType":3,"codec":"srt"},
                    {"id":5,"streamType":3,"codec":"pgs","decision":"burn","selected":true}
                ]}]}]}]
            }}""",
        )
        assertEquals("transcode", multiTrackDecision.videoDecision)
        assertEquals("copy", multiTrackDecision.audioDecision)
        assertEquals("burn", multiTrackDecision.subtitleDecision)

        // 2. Dynamic buildControlledTranscodeProfileExtra gates hevc & ac3/eac3 by capabilities/BT/FFmpeg
        val btH264Only = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = setOf("ac3", "eac3"),
            bluetoothAudioActive = true,
        )
        val restrictedExtra = PlexClient.buildControlledTranscodeProfileExtra(
            deviceCapabilities = btH264Only,
            ffmpegAudioAvailable = false,
        )
        assertTrue("videoCodec=h264&" in restrictedExtra)
        assertFalse("hevc" in restrictedExtra)
        assertTrue("audioCodec=aac&" in restrictedExtra)
        assertFalse("ac3" in restrictedExtra)
        assertFalse("eac3" in restrictedExtra)

        // 3. Separate summaryCache vs detailCache, 60s monotonic TTL, scrobble invalidation, and SHA-256 token keys
        assertEquals("Aa".hashCode(), "BB".hashCode()) // Verify classic 32-bit hashCode collision
        val detailFetches = AtomicInteger(0)
        val hubFetches = AtomicInteger(0)
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val tok = req.header("X-Plex-Token").orEmpty()
                val body = when {
                    path == "/library/sections/1/all" ->
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"500","key":"/library/metadata/500","type":"movie","title":"Summary Only"}]}}"""
                    path == "/library/metadata/500" -> {
                        val n = detailFetches.incrementAndGet()
                        """{"MediaContainer":{"Metadata":[{
                            "ratingKey":"500","key":"/library/metadata/500","type":"movie","title":"Detail #$n",
                            "Marker":[{"id":1,"type":"intro","startTimeOffset":1000,"endTimeOffset":5000}],
                            "Media":[{"id":10,"container":"mkv","Part":[{"id":20,"key":"/library/parts/20/file.mkv","Stream":[{"id":1,"streamType":1,"codec":"hevc"}]}]}]
                        }]}}"""
                    }
                    path == "/hubs" -> {
                        hubFetches.incrementAndGet()
                        """{"MediaContainer":{"Hub":[{"hubIdentifier":"home.continue","title":"Hub-$tok","Metadata":[{"ratingKey":"500","key":"/library/metadata/500","type":"movie","title":"Item-$tok"}]}]}}"""
                    }
                    else -> """{"MediaContainer":{"size":0}}"""
                }
                jsonResponse(req, 200, body)
            }
            .build()

        var fakeNowMs = 1_000L
        val client = PlexClient(IptvHttpClient(okClient)).apply {
            monotonicNowMs = { fakeNowMs }
        }
        val base = "https://203-0-113-42.abc.plex.direct:32400"

        // Lightweight list fetch populates summaryCache, NOT detailCache
        val summary = client.fetchSectionItems(base, "tok-a", "cid-1", "1").single()
        assertEquals("Summary Only", summary.title)
        assertTrue(summary.markers.isEmpty())

        // fetchMetadataDetail MUST hit network (not serve zero-marker summary item!)
        val d1 = client.fetchMetadataDetail(base, "tok-a", "cid-1", "500")
        assertNotNull(d1)
        assertEquals("Detail #1", d1.title)
        assertEquals(1, d1.markers.size)
        assertEquals(1, detailFetches.get())

        // Within 60s TTL -> cached hit
        fakeNowMs += 30_000L
        val d1Cached = client.fetchMetadataDetail(base, "tok-a", "cid-1", "500")
        assertEquals("Detail #1", d1Cached?.title)
        assertEquals(1, detailFetches.get())

        // Past 60s TTL -> refetches fresh detail
        fakeNowMs += 35_000L
        val d2 = client.fetchMetadataDetail(base, "tok-a", "cid-1", "500")
        assertEquals("Detail #2", d2?.title)
        assertEquals(2, detailFetches.get())

        // scrobble invalidates detailCache immediately even within TTL
        client.scrobble(base, "tok-a", "cid-1", "500")
        val d3 = client.fetchMetadataDetail(base, "tok-a", "cid-1", "500")
        assertEquals("Detail #3", d3?.title)
        assertEquals(3, detailFetches.get())

        // Colliding 32-bit hashCode tokens ("Aa" vs "BB") stay completely isolated via SHA-256 cache keys
        val hubsAa = client.fetchHomeHubs(base, "Aa", "cid-1")
        val hubsBb = client.fetchHomeHubs(base, "BB", "cid-1")
        assertEquals("Hub-Aa", hubsAa.single().title)
        assertEquals("Hub-BB", hubsBb.single().title)
        assertEquals(2, hubFetches.get())
    }

    // =========================================================================
    // P1-32 & P2-32: PlexTranscodeDownloader /decision pre-flight, resume reset,
    //                playlist shrink reset, sink reuse/batching, pause/cancel guard,
    //                bounded /stop on failed start.m3u8
    // =========================================================================

    @Test
    fun p1_32_p2_32_plexTranscodeDownloaderDecisionPreflightResumeResetBatchingAndGuards() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val baseUrl = "https://203-0-113-42.abc.plex.direct:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-dl",
            clientIdentifier = "cid-dl",
            serverMachineId = "mach-dl",
            wanBaseUrls = listOf(baseUrl),
        )
        val item = PlexMediaItem(
            ratingKey = "701",
            key = "/library/metadata/701",
            type = "movie",
            title = "Transcode DL Film",
            media = listOf(
                PlexMediaVersion(
                    container = "mkv",
                    parts = listOf(PlexMediaPart(id = 71L, key = "/library/parts/71/file.mkv", container = "mkv")),
                ),
            ),
        )

        val requestSequence = CopyOnWriteArrayList<String>()
        val stopCalls = CopyOnWriteArrayList<String>()
        val segmentCount = AtomicInteger(15)
        val seg0Requests = AtomicInteger(0)
        val corruptSegment = AtomicBoolean(false)
        val failStartWith500 = AtomicBoolean(false)
        val wifiConnected = AtomicBoolean(true)
        val dropWifiAfterSegment = AtomicInteger(-1)

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                requestSequence.add(url)
                when {
                    "/video/:/transcode/universal/decision" in url ->
                        jsonResponse(req, 200, """{"MediaContainer":{"generalDecisionCode":1001}}""")
                    "/video/:/transcode/universal/start.m3u8" in url -> if (failStartWith500.get()) {
                        jsonResponse(req, 500, "{}")
                    } else {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4000000\nsession/s1/base/index.m3u8\n"
                                .toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
                    }
                    "/session/s1/base/index.m3u8" in url -> {
                        val n = segmentCount.get()
                        val lines = buildString {
                            append("#EXTM3U\n")
                            for (i in 0 until n) {
                                append("#EXTINF:2.0,\nseg_$i.ts\n")
                            }
                            append("#EXT-X-ENDLIST\n")
                        }
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(lines.toResponseBody("application/vnd.apple.mpegurl".toMediaType())).build()
                    }
                    "/session/s1/base/seg_" in url -> {
                        val idx = url.substringAfter("seg_").substringBefore(".ts").toInt()
                        if (idx == 0) seg0Requests.incrementAndGet()
                        if (dropWifiAfterSegment.get() == idx) {
                            dropWifiAfterSegment.set(-1)
                            wifiConnected.set(false)
                        }
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body((if (corruptSegment.get()) "<html>login</html>" else "S$idx!").encodeToByteArray().toResponseBody("video/mp2t".toMediaType())).build()
                    }
                    "/video/:/transcode/universal/stop" in url -> {
                        stopCalls.add(url)
                        jsonResponse(req, 200, "{}")
                    }
                    else -> jsonResponse(req, 404, "{}")
                }
            }
            .build()

        try {
            val plexClient = PlexClient(IptvHttpClient(okClient))
            val activeDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                isWifiConnected = { wifiConnected.get() },
                sleeper = { _ -> },
            )

            // 1. 15-segment download calls /decision BEFORE start.m3u8 with dynamic profile and writes exact .ts bytes
            val btCaps = DeviceCapabilitySnapshot(
                videoCodecs = setOf("h264"),
                supportsDolbyVisionDisplay = false,
                passthroughAudioCodecs = emptySet(),
                bluetoothAudioActive = true,
            )
            activeDownloader.enqueue(
                downloadId = "dl_15seg",
                item = item,
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                baseUrl = baseUrl,
                token = "tok-dl",
            )
            val done15 = activeDownloader.downloadTranscoded(
                downloadId = "dl_15seg",
                item = item,
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                deviceCapabilities = btCaps,
                ffmpegAudioAvailable = false,
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done15.status)
            assertTrue(done15.localPath.endsWith(".ts"))
            assertEquals((0 until 15).joinToString("") { "S$it!" }, File(done15.localPath).readText())
            val decIdx = requestSequence.indexOfFirst { "/video/:/transcode/universal/decision" in it }
            val startIdx = requestSequence.indexOfFirst { "/video/:/transcode/universal/start.m3u8" in it }
            assertTrue(decIdx in 0 until startIdx, "Expected /decision before start.m3u8")
            val decodedDec = URLDecoder.decode(requestSequence[decIdx], "UTF-8")
            assertTrue("videoCodec=h264&" in decodedDec && "audioCodec=aac&" in decodedDec)

            // 2. Wi-Fi pause stops server session (sessionStopped=true in .ckpt); resume restarts cleanly from seg 0 (no splice!)
            seg0Requests.set(0)
            segmentCount.set(5)
            wifiConnected.set(true)
            dropWifiAfterSegment.set(2)
            activeDownloader.enqueue(
                downloadId = "dl_pause_reset",
                item = item.copy(ratingKey = "702"),
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                baseUrl = baseUrl,
                token = "tok-dl",
            )
            val paused = activeDownloader.downloadTranscoded(
                downloadId = "dl_pause_reset",
                item = item.copy(ratingKey = "702"),
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                wifiOnly = true,
            )
            assertEquals(VodDownloadEntity.STATUS_PAUSED, paused.status)
            assertEquals(0L, paused.bytesDownloaded)
            assertFalse(File("${paused.localPath}.ckpt").exists())
            assertFalse(File("${paused.localPath}.part").exists())
            wifiConnected.set(true)
            val resumed = activeDownloader.downloadTranscoded(
                downloadId = "dl_pause_reset",
                item = item.copy(ratingKey = "702"),
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                wifiOnly = true,
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, resumed.status)
            assertEquals(2, seg0Requests.get(), "Resume after stopped session must restart cleanly from segment 0")
            assertEquals((0 until 5).joinToString("") { "S$it!" }, File(resumed.localPath).readText())

            // 3. Playlist shrink below checkpointed completedCount resets cleanly from segment 0
            segmentCount.set(3)
            val shrinkRow = activeDownloader.enqueue(
                downloadId = "dl_shrink",
                item = item.copy(ratingKey = "703"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                baseUrl = baseUrl,
                token = "tok-dl",
            )
            File("${shrinkRow.localPath}.part").writeText("STALE-PART")
            File("${shrinkRow.localPath}.ckpt").writeText("8:10:sess-fixed")
            val shrinkDone = activeDownloader.downloadTranscoded(
                downloadId = "dl_shrink",
                item = item.copy(ratingKey = "703"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
                sessionIdentifier = "sess-fixed",
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, shrinkDone.status)
            assertEquals("S0!S1!S2!", File(shrinkDone.localPath).readText())

            corruptSegment.set(true)
            activeDownloader.enqueue(
                downloadId = "dl_corrupt", item = item, mode = PlexDownloadMode.TRANSCODED_480P_2M,
                baseUrl = baseUrl, token = "tok-dl",
            )
            val rejected = activeDownloader.downloadTranscoded(
                downloadId = "dl_corrupt", item = item, mode = PlexDownloadMode.TRANSCODED_480P_2M,
                config = cfg, baseUrl = baseUrl, routeTier = PlexRouteTier.WAN,
            )
            assertEquals(VodDownloadEntity.STATUS_FAILED, rejected.status)
            assertFalse(File(rejected.localPath).exists())
            corruptSegment.set(false)

            // 4. pause() cannot overwrite STATUS_CANCELLED
            activeDownloader.enqueue(
                downloadId = "dl_cancel_guard",
                item = item.copy(ratingKey = "704"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                baseUrl = baseUrl,
                token = "tok-dl",
            )
            activeDownloader.cancel("dl_cancel_guard")
            activeDownloader.pause("dl_cancel_guard")
            assertEquals(VodDownloadEntity.STATUS_CANCELLED, db.vodDownloadDao().getById("dl_cancel_guard")?.status)

            // 5. Immediate start.m3u8 HTTP 500 when /decision returns 404 still attempts stopTranscodeSession
            stopCalls.clear()
            failStartWith500.set(true)
            val failOnlyClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url.toString()
                    when {
                        "/video/:/transcode/universal/decision" in url -> jsonResponse(req, 404, "{}")
                        "/video/:/transcode/universal/start.m3u8" in url -> jsonResponse(req, 500, "{}")
                        "/video/:/transcode/universal/stop" in url -> {
                            stopCalls.add(url)
                            jsonResponse(req, 200, "{}")
                        }
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
                .build()
            val failDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = PlexClient(IptvHttpClient(failOnlyClient)),
                sleeper = { _ -> },
            )
            failDownloader.enqueue(
                downloadId = "dl_fail500",
                item = item.copy(ratingKey = "705"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                baseUrl = baseUrl,
                token = "tok-dl",
            )
            val failed = failDownloader.downloadTranscoded(
                downloadId = "dl_fail500",
                item = item.copy(ratingKey = "705"),
                mode = PlexDownloadMode.TRANSCODED_480P_2M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.WAN,
            )
            assertEquals(VodDownloadEntity.STATUS_FAILED, failed.status)
            assertEquals(1, stopCalls.size, "An ambiguous start must trigger one session stop")
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // P1-33 & P2-32: PlexSmartDownloadManager concurrency, blank serverMachineId,
    //                wifiOnly short-circuit, quota pre-check + outer break,
    //                no smart-owned mark without playable part, orphaned profile skip
    // =========================================================================

    @Test
    fun p1_33_p2_32_plexSmartDownloadManagerConcurrencyBlankServerWifiQuotaAndOrphanedProfile() = runBlocking {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val baseUrl = "https://203-0-113-42.abc.plex.direct:32400"
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "tok-smart",
            serverAccessToken = "tok-smart",
            clientIdentifier = "cid-smart",
            serverMachineId = "mach-smart",
            wanBaseUrls = listOf(baseUrl),
        )
        val networkCalls = AtomicInteger(0)
        val fetchedPaths = CopyOnWriteArrayList<String>()
        val downloadEntered = CompletableDeferred<Unit>()
        val releaseDownload = CompletableDeferred<Unit>()
        val blockFirstPartDownload = AtomicBoolean(false)
        val episodesPayload = """{"MediaContainer":{"Metadata":[
            {"ratingKey":"ep-10","key":"/library/metadata/ep-10","type":"episode","title":"Ep 10","grandparentRatingKey":"show-1","grandparentTitle":"Show 1","parentIndex":1,"index":1,"duration":3600000,"viewCount":0,
             "Media":[{"id":1,"container":"mkv","Part":[{"id":101,"key":"/library/parts/101/file.mkv","size":1024,"container":"mkv","Stream":[{"id":1,"streamType":1,"codec":"h264"}]}]}]}
        ]}}"""

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                networkCalls.incrementAndGet()
                fetchedPaths.add(path)
                when {
                    path == "/library/metadata/show-1/allLeaves" -> jsonResponse(req, 200, episodesPayload)
                    path == "/library/metadata/show-quota-2/allLeaves" -> jsonResponse(
                        req,
                        200,
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"ep-small","key":"/library/metadata/ep-small","type":"episode","title":"Small Ep","grandparentRatingKey":"show-quota-2","grandparentTitle":"Show Quota 2","parentIndex":1,"index":1,"duration":60000,"viewCount":0,"Media":[{"id":2,"container":"mkv","Part":[{"id":202,"key":"/library/parts/202/file.mkv","size":128,"container":"mkv","Stream":[{"id":2,"streamType":1,"codec":"h264"}]}]}]}]}}""",
                    )
                    path == "/library/metadata/show-2/allLeaves" ->
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[{"ratingKey":"ep-nopart","key":"/library/metadata/ep-nopart","type":"episode","title":"No Part","grandparentRatingKey":"show-2","parentIndex":1,"index":1,"viewCount":0}]}}""")
                    path == "/library/metadata/ep-nopart" ->
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[{"ratingKey":"ep-nopart","key":"/library/metadata/ep-nopart","type":"episode","title":"No Part","grandparentRatingKey":"show-2","parentIndex":1,"index":1,"viewCount":0,"Media":[]}]}}""")
                    path == "/library/parts/202/file.mkv" -> {
                        val bytes = "SMALL-OK".encodeToByteArray()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Length", bytes.size.toString())
                            .body(bytes.toResponseBody("video/x-matroska".toMediaType())).build()
                    }
                    path == "/library/parts/101/file.mkv" -> {
                        if (blockFirstPartDownload.compareAndSet(true, false)) {
                            downloadEntered.complete(Unit)
                            runBlocking { releaseDownload.await() }
                        }
                        val bytes = "MKV-DATA".encodeToByteArray()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Length", bytes.size.toString())
                            .body(bytes.toResponseBody("video/x-matroska".toMediaType())).build()
                    }
                    else -> jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[]}}""")
                }
            }
            .build()

        try {
            db.userProfileDao().upsert(UserProfileEntity(id = "default", name = "Default"))
            val plexClient = PlexClient(IptvHttpClient(okClient))

            // 1. wifiOnly + !autoDeleteWatchedAndSynced off Wi-Fi does ZERO network fetches
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "",
                    seriesRatingKey = "show-1",
                    seriesTitle = "Show 1",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = true,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            val offWifiMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { false },
            )
            val offWifiRes = offWifiMgr.evaluateAndSync(cfg, baseUrl)
            assertEquals(0, networkCalls.get())
            assertEquals(1, offWifiRes.skippedWifi)

            // 2. Orphaned deleted-profile rule is skipped completely
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "deleted-profile",
                    serverMachineId = "mach-smart",
                    seriesRatingKey = "show-orphan",
                    seriesTitle = "Orphan",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )

            // 3. Concurrency: pruneWatchedAndSynced is NOT blocked while a smart download is running,
            //    and blank rule.serverMachineId is normalized so the download can later be pruned!
            blockFirstPartDownload.set(true)
            val onWifiMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { true },
            )
            val syncDeferred = async(Dispatchers.IO) {
                onWifiMgr.evaluateAndSync(cfg, baseUrl)
            }
            withTimeout(5_000L) { downloadEntered.await() }
            // Must acquire syncMutex immediately without waiting for releaseDownload!
            val concurrentPruned = withTimeout(2_000L) { onWifiMgr.pruneWatchedAndSynced() }
            assertEquals(0, concurrentPruned)
            releaseDownload.complete(Unit)
            val syncRes = syncDeferred.await()
            assertEquals(1, syncRes.enqueuedCount)
            assertTrue(fetchedPaths.none { "/library/metadata/show-orphan/allLeaves" in it })
            assertTrue(db.vodDownloadDao().getForProfile("default").any { it.itemId == "ep-10" })

            // Now enable autoDelete on the blank-serverMachineId rule and confirm prune removes the watched episode!
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "",
                    seriesRatingKey = "show-1",
                    seriesTitle = "Show 1",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            val pruned = onWifiMgr.pruneWatchedAndSynced(
                profileId = "default",
                watchedRatingKeys = setOf("ep-10"),
                seriesRatingKey = "show-1",
                serverMachineId = "mach-smart",
            )
            assertEquals(1, pruned)
            assertTrue(db.vodDownloadDao().getForProfile("default").none { it.itemId == "ep-10" })

            // 4. Unplayable episode (empty parts) is NEVER marked in .plex_smart_owned.json
            db.plexDownloadRuleDao().deleteByKey("default", "", "show-1")
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "mach-smart",
                    seriesRatingKey = "show-2",
                    seriesTitle = "Show 2",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            val noPartRes = onWifiMgr.evaluateAndSync(cfg, baseUrl)
            assertEquals(0, noPartRes.enqueuedCount)
            val ownedFile = File(downloadsDir, ".plex_smart_owned.json")
            assertTrue(!ownedFile.exists() || "ep-nopart" !in ownedFile.readText())

            // 5. When usedBytes < maxStorageBytes, transcoded quota pre-check skips the over-quota episode
            //    in show-1 without stopping all rules, allowing a subsequent rule's smaller episode to download.
            db.plexDownloadRuleDao().deleteByKey("default", "mach-smart", "show-2")
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "mach-smart",
                    seriesRatingKey = "show-1",
                    seriesTitle = "Show 1",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.TRANSCODED_1080P_8M.name,
                    enabled = true,
                    updatedAtEpochMs = 2_000L,
                ),
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "mach-smart",
                    seriesRatingKey = "show-quota-2",
                    seriesTitle = "Show Quota 2",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = false,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                    updatedAtEpochMs = 1_000L,
                ),
            )
            fetchedPaths.clear()
            val tinyQuotaMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { true },
                maxStorageBytes = 10_000L, // 1-hour 8 Mbps transcode needs ~3.6 GB >> 10 KB, while 128 B original fits
            )
            val quotaRes = tinyQuotaMgr.evaluateAndSync(cfg, baseUrl)
            assertEquals(1, quotaRes.skippedQuota)
            assertEquals(1, quotaRes.enqueuedCount)
            assertTrue(fetchedPaths.any { "/library/metadata/show-quota-2/allLeaves" in it })
            assertTrue(
                db.vodDownloadDao().getForProfile("default").any {
                    it.itemId == "ep-small" && it.status == VodDownloadEntity.STATUS_COMPLETED
                },
            )
        } finally {
            okClient.closeForTest()
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // P1-33: PlexPlaybackPlanner 401/403 propagation, fail-closed, session rotate
    // =========================================================================

    @Test
    fun p1_33_plexPlaybackPlannerAuthPropagationFailClosedAndSessionRotation() = runTest {
        val cfg = PlexConfig(enabled = true, serverAccessToken = "tok", clientIdentifier = "cid")
        val part = PlexMediaPart(
            id = 1L,
            key = "/library/parts/1/file.mkv",
            container = "mkv",
            streams = listOf(
                PlexMediaStream(10L, 1, "h264"),
                PlexMediaStream(20L, 2, "aac"),
                PlexMediaStream(30L, 3, "srt", key = "/library/streams/30", forced = true),
            ),
        )
        val item = PlexMediaItem(
            ratingKey = "1",
            key = "/library/metadata/1",
            type = "movie",
            title = "Auth Check",
            media = listOf(PlexMediaVersion(bitrateKbps = 5_000, container = "mkv", parts = listOf(part))),
        )
        val route = PlexEndpointProbeResult("https://plex.example.test", PlexRouteTier.WAN)

        // 401 and 403 propagate even in AUTO mode (never swallowed by failOpen = true)
        for (code in listOf(401, 403)) {
            val authPlanner = PlexPlaybackPlanner { _, _, _ -> throw PlexHttpException(code, "HTTP $code") }
            val thrown = assertFailsWith<PlexHttpException> {
                authPlanner.planPlayback(cfg, item, route = route, modeOverride = PlexPlaybackMode.AUTO)
            }
            assertEquals(code, thrown.statusCode)
        }

        // Forced-burn decline rotates sessionIdentifier across /decision #2, start.m3u8, AND headers
        val seenSessions = mutableListOf<Pair<String, String>>()
        val rotatePlanner = PlexPlaybackPlanner { url, headers, _ ->
            seenSessions.add(url to headers["X-Plex-Session-Identifier"].orEmpty())
            PlexTranscodeDecision(videoDecision = "transcode", subtitleDecision = "none")
        }
        val plan = rotatePlanner.planPlayback(
            cfg, item, route = route,
            modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE,
            selectedSubtitleStreamId = 30L,
            subtitlePolicy = PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED,
        )
        assertEquals(2, seenSessions.size)
        assertTrue("subtitles=burn" in seenSessions[0].first)
        assertTrue("subtitles=none" in seenSessions[1].first)
        assertNotEquals(seenSessions[0].second, seenSessions[1].second)
        assertEquals(seenSessions[1].second, plan.sessionIdentifier)
        assertEquals(plan.sessionIdentifier, plan.headers["X-Plex-Session-Identifier"])
    }

    // =========================================================================
    // P1-33: PlexOfflineOutboxSyncer permanent 404, deleted item, retry cap
    // =========================================================================

    @Test
    fun p1_33_plexOfflineOutboxSyncerPermanent404DeletedItemAndRetryCap() = runTest {
        val (db, dir) = createTempDb()
        val baseUrl = "https://203-0-113-42.abc.plex.direct:32400"
        val timelineKeys = CopyOnWriteArrayList<String>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    "/library/metadata/404-item" in url -> jsonResponse(req, 404, "{}")
                    "/library/metadata/deleted-item" in url -> jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[]}}""")
                    "/library/metadata/400-item" in url -> jsonResponse(req, 400, "{}")
                    "/library/metadata/500-item" in url -> jsonResponse(req, 500, "{}")
                    "/:/timeline" in url -> {
                        timelineKeys.add(url)
                        jsonResponse(req, 200, "{}")
                    }
                    else -> jsonResponse(req, 200, "{}")
                }
            }
            .build()

        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "acct",
                serverAccessToken = "tok",
                serverMachineId = "srv-1",
                clientIdentifier = "cid",
                ownerUserUuid = "u1",
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "404-item", positionMs = 10_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 1_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "deleted-item", positionMs = 20_000L, durationMs = 100_000L,
                    markedWatched = true, updatedAtEpochMs = 2_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "400-item", positionMs = 25_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 2_500L,
                    retryCount = PlexOfflineOutboxSyncer.MAX_RETRY_ATTEMPTS - 1,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "500-item", positionMs = 30_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 3_000L,
                    retryCount = 0,
                ),
            )

            val client = PlexClient(IptvHttpClient(okClient))
            // Run 12 flushes (> MAX_RETRY_ATTEMPTS): 404/deleted/400-exhausted are evicted, while transient 500 survives.
            repeat(12) {
                PlexOfflineOutboxSyncer.flushPending(db, client, cfg, baseUrl, "Test", { 10_000L })
            }

            val remaining = dao.getPending().filter { it.serverMachineId == "srv-1" }
            assertEquals(listOf("500-item"), remaining.map { it.ratingKey })
            assertEquals(0, remaining.single().retryCount)
            assertTrue(timelineKeys.isEmpty())

            // H07: Transport failures (IOException) break the loop immediately without incrementing retryCount or evicting.
            val ioClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
                .newBuilder()
                .addInterceptor { throw java.io.IOException("LAN unreachable") }
                .build()
            val offlinePlexClient = PlexClient(IptvHttpClient(ioClient))
            repeat(12) {
                PlexOfflineOutboxSyncer.flushPending(db, offlinePlexClient, cfg, baseUrl, "Test", { 20_000L })
            }
            val afterOffline = dao.getPending().filter { it.serverMachineId == "srv-1" }
            assertEquals(listOf("500-item"), afterOffline.map { it.ratingKey })
            assertEquals(0, afterOffline.single().retryCount)

            // H07: Strictly newer revision via upsertIfNewer resets retryCount to 0.
            dao.recordAttemptFailureIfRevisionMatches("default", "u1", "srv-1", "500-item", 3_000L, "err")
            assertEquals(1, dao.getPending().filter { it.serverMachineId == "srv-1" }.single().retryCount)
            dao.upsertIfNewer(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "500-item", positionMs = 45_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 5_000L,
                ),
            )
            assertEquals(0, dao.getPending().filter { it.serverMachineId == "srv-1" }.single().retryCount)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun l286_l287_plexOfflineOutboxAgedRowAttemptedBeforeAbandonmentAndNewerOfflineRewindReplayed() = runTest {
        val (db, dir) = createTempDb()
        val baseUrl = "https://203-0-113-42.abc.plex.direct:32400"
        val metadataRequests = CopyOnWriteArrayList<String>()
        val timelineRequests = CopyOnWriteArrayList<String>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    "/library/metadata/aged-500" in url -> {
                        metadataRequests.add("aged-500")
                        jsonResponse(req, 500, "{}")
                    }
                    "/library/metadata/aged-ok" in url -> {
                        metadataRequests.add("aged-ok")
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[{"ratingKey":"aged-ok","title":"Aged OK","type":"movie","duration":100000,"viewOffset":0,"viewCount":0}]}}""")
                    }
                    "/library/metadata/rewind-newer" in url -> {
                        metadataRequests.add("rewind-newer")
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[{"ratingKey":"rewind-newer","title":"Rewind Newer","type":"movie","duration":100000,"viewOffset":50000,"lastViewedAt":1500,"viewCount":0}]}}""")
                    }
                    "/library/metadata/server-newer" in url -> {
                        metadataRequests.add("server-newer")
                        jsonResponse(req, 200, """{"MediaContainer":{"Metadata":[{"ratingKey":"server-newer","title":"Server Newer","type":"movie","duration":100000,"viewOffset":5000,"lastViewedAt":2500,"viewCount":0}]}}""")
                    }
                    "/:/timeline" in url -> {
                        timelineRequests.add(url)
                        jsonResponse(req, 200, "{}")
                    }
                    else -> jsonResponse(req, 200, "{}")
                }
            }
            .build()

        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "acct",
                serverAccessToken = "tok",
                serverMachineId = "srv-1",
                clientIdentifier = "cid",
                ownerUserUuid = "u1",
            )
            val nowFlushMs = 1_000L + PlexOfflineOutboxSyncer.MAX_TRANSIENT_AGE_MS + 60_000L
            // L286: Aged >30d rows are attempted once before abandonment (not skipped or falsely marked synced)
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "aged-ok", positionMs = 25_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 1_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "aged-500", positionMs = 25_000L, durationMs = 100_000L,
                    markedWatched = true, updatedAtEpochMs = 1_000L,
                ),
            )
            val flushedAged = PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = PlexClient(IptvHttpClient(okClient)),
                config = cfg,
                baseUrl = baseUrl,
                deviceName = "Test",
                nowEpochMs = { nowFlushMs },
            )
            assertEquals(1, flushedAged)
            assertTrue("aged-ok" in metadataRequests)
            assertTrue("aged-500" in metadataRequests)
            assertNotNull(dao.getByKey("default", "u1", "srv-1", "aged-ok")?.syncedAtEpochMs)
            val abandonedRow = assertNotNull(dao.getByKey("default", "u1", "srv-1", "aged-500"))
            assertNull(abandonedRow.syncedAtEpochMs)
            assertEquals("abandoned", abandonedRow.lastError)
            assertTrue(dao.getPending().filter { it.serverMachineId == "srv-1" }.isEmpty())

            // Re-queuing after abandonment must NOT carry over sticky markedWatched from the abandoned row (Daos.kt:2288)
            assertTrue(
                dao.upsertIfNewer(
                    PlexOfflineProgressOutboxEntity(
                        profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                        ratingKey = "aged-500", positionMs = 12_000L, durationMs = 100_000L,
                        markedWatched = false, updatedAtEpochMs = nowFlushMs,
                    ),
                ),
            )
            assertFalse(assertNotNull(dao.getByKey("default", "u1", "srv-1", "aged-500")).markedWatched)

            // L287: Newer offline rewind (updatedAt = 2000s > server lastViewedAt = 1500s) is replayed even though viewOffsetMs > positionMs
            timelineRequests.clear()
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "rewind-newer", positionMs = 10_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 2_000_000L,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default", plexUserUuid = "u1", serverMachineId = "srv-1",
                    ratingKey = "server-newer", positionMs = 10_000L, durationMs = 100_000L,
                    markedWatched = false, updatedAtEpochMs = 2_000_000L,
                ),
            )
            val flushedL287 = PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = PlexClient(IptvHttpClient(okClient)),
                config = cfg,
                baseUrl = baseUrl,
                deviceName = "Test",
                nowEpochMs = { 2_500_000L },
            )
            assertEquals(2, flushedL287)
            assertEquals(1, timelineRequests.size)
            assertTrue("ratingKey=rewind-newer" in timelineRequests.single())
            assertTrue("time=10000" in timelineRequests.single())
            assertNotNull(dao.getByKey("default", "u1", "srv-1", "rewind-newer")?.syncedAtEpochMs)
            assertNotNull(dao.getByKey("default", "u1", "srv-1", "server-newer")?.syncedAtEpochMs)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // P1-33: PlexEndpointRacer LAN priority, smbShare validation, Windows paths
    // =========================================================================

    @Test
    fun p1_33_plexEndpointRacerLanPrioritySmbShareSanitizationAndWindowsCaseInsensitivePath() = runTest {
        val cfg = PlexConfig(
            enabled = true,
            accountToken = "acct",
            serverMachineId = "m1",
            lanBaseUrls = listOf("http://192.168.0.50:32400"),
            wanBaseUrls = listOf("https://203-0-113-5.abc.plex.direct:32400"),
            allowSmbDirectPath = true,
            smbPathMappings = listOf(
                PlexSmbPathMapping(serverPathPrefix = "D:\\Media", smbShare = "media"),
                PlexSmbPathMapping(serverPathPrefix = "/bad1", smbShare = "media/sub"),
                PlexSmbPathMapping(serverPathPrefix = "/bad2", smbShare = "my share"),
                PlexSmbPathMapping(serverPathPrefix = "/bad3", smbShare = ".."),
            ),
        )

        // Waking LAN at 480ms beats fast WAN at 450ms (400ms stagger + 50ms probe)
        val wakingLanRacer = PlexEndpointRacer(
            identityProbe = { url, _ ->
                if (url.startsWith("http://192.168.")) {
                    delay(480L)
                    PlexEndpointProbeResult(url, PlexRouteTier.LAN_HTTP, "m1")
                } else {
                    delay(50L)
                    PlexEndpointProbeResult(url, PlexRouteTier.WAN, "m1")
                }
            },
        )
        val winner = wakingLanRacer.raceBestEndpoint(cfg)
        assertNotNull(winner)
        assertEquals(PlexRouteTier.LAN_HTTP, winner.tier)
        assertEquals("http://192.168.0.50:32400", winner.baseUrl)

        // Invalid smbShare names rejected; Windows drive prefix matched case-insensitively
        assertNull(PlexEndpointRacer.resolveSmbTarget(cfg, "http://192.168.0.50:32400", "/bad1/file.mkv"))
        assertNull(PlexEndpointRacer.resolveSmbTarget(cfg, "http://192.168.0.50:32400", "/bad2/file.mkv"))
        assertNull(PlexEndpointRacer.resolveSmbTarget(cfg, "http://192.168.0.50:32400", "/bad3/file.mkv"))
        val winTarget = PlexEndpointRacer.resolveSmbTarget(cfg, "http://192.168.0.50:32400", "d:\\media\\Movies\\Film.mkv")
        assertNotNull(winTarget)
        assertEquals("plexsmb://media/Movies/Film.mkv", winTarget.plexSmbUri)
    }

    // =========================================================================
    // P1-33: Bounded SSE drain, WatchHistory isolation, isDolbyVision,
    //        subtitle JSON/regex, empty-body Content-Type, CGNAT, buildImageUrl,
    //        normalizeServerBaseUrl '@' check
    // =========================================================================

    @Test
    fun p1_33_plexActivityEventsBoundedSseDrainWatchHistoryIsolationAndPlexClientValidation(): Unit = runBlocking {
        // 1. readBoundedSseLine drains >64 KiB line without EOFException and recovers for the next valid event
        val oversizedPayload = "data: " + "x".repeat(PlexActivityEvents.MAX_FRAME + 10_000) + "\n\n" +
            "data: {\"NotificationContainer\":{\"type\":\"playing\",\"PlaySessionStateNotification\":[{\"state\":\"stopped\",\"clientIdentifier\":\"other\"}]}}\n\n"
        val buf = Buffer().writeUtf8(oversizedPayload)
        val events = PlexActivityEvents("self")
        var stopCount = 0
        var sawOversized = false
        while (true) {
            when (val res = readBoundedSseLine(buf, PlexActivityEvents.MAX_FRAME)) {
                BoundedSseLine.Eof -> break
                BoundedSseLine.Oversized -> {
                    sawOversized = true
                    events.discardCurrentFrame()
                }
                is BoundedSseLine.Text -> if (events.accept(res.line)) stopCount++
            }
        }
        assertTrue(sawOversized)
        assertEquals(1, stopCount)

        // 2. PlexWatchHistory isolates non-IOException failures per section
        val sections = listOf(PlexLibrarySection("1", "Broken", "movie"), PlexLibrarySection("2", "TV", "show"))
        val attempted = java.util.concurrent.CopyOnWriteArrayList<String>()
        val history = com.dialbird.app.plex.collectWatchHistory(sections) { section ->
            attempted.add(section.key)
            if (section.key == "1") throw IllegalStateException("Unexpected section boom")
            listOf(PlexMediaItem(ratingKey = "ep-9", key = "/library/metadata/ep-9", type = "episode",
                title = "Survived", viewCount = 1, lastViewedAt = 100L))
        }
        assertEquals(setOf("1", "2"), attempted.toSet())
        assertEquals(listOf("ep-9"), history.map { it.ratingKey })

        // 3. PlexMediaStream.isDolbyVision rejects "Advanced Simple" / "dvvideo", accepts DV profiles
        assertFalse(PlexMediaStream(id = 1, streamType = 1, codec = "mpeg4", profile = "Advanced Simple").isDolbyVision)
        assertFalse(PlexMediaStream(id = 2, streamType = 1, codec = "dvvideo", profile = "dvvideo").isDolbyVision)
        assertTrue(PlexMediaStream(id = 3, streamType = 1, codec = "hevc", profile = "dvhe.08.06").isDolbyVision)
        assertTrue(PlexMediaStream(id = 4, streamType = 1, codec = "hevc", profile = "dvh1").isDolbyVision)
        assertTrue(PlexMediaStream(id = 5, streamType = 1, codec = "hevc", profile = "Dolby Vision").isDolbyVision)
        assertTrue(PlexMediaStream(id = 6, streamType = 1, codec = "hevc", dolbyVisionProfile = 8).isDolbyVision)

        // 4. parseSubtitleMatches wraps malformed JSON in IOException and accepts BCP-47 tags + underscore codecs
        assertFailsWith<IOException> {
            PlexClient.parseSubtitleMatches("<html>not json</html>", "42", "en")
        }
        val bcpMatches = PlexClient.parseSubtitleMatches(
            """{"MediaContainer":{"Stream":[
                {"key":"p://1","languageCode":"pt-br","codec":"hdmv_pgs_subtitle","providerTitle":"OS"},
                {"key":"p://2","languageCode":"zh-cn","codec":"dvd_subtitle","providerTitle":"OS"}
            ]}}""",
            ratingKey = "42",
            language = "pt-br",
        )
        assertEquals(2, bcpMatches.size)
        assertEquals("pt-br", bcpMatches[0].language)
        assertEquals("hdmv_pgs_subtitle", bcpMatches[0].codec)

        // 5. Empty-body POST/PUT omits Content-Type header
        val capturedContentTypes = CopyOnWriteArrayList<Pair<String, String?>>()
        val headerHttp = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedContentTypes.add(req.method to req.body?.contentType()?.toString())
                val body = if ("/switch" in req.url.encodedPath) {
                    """{"uuid":"u2","id":2,"title":"User","authToken":"u2-tok"}"""
                } else {
                    """{"MediaContainer":{"size":0}}"""
                }
                jsonResponse(req, 200, body)
            }
            .build()
        val hdrClient = PlexClient(IptvHttpClient(headerHttp))
        hdrClient.switchHomeUser("acct-tok", "u2", "cid")
        hdrClient.selectPartStreams("https://203-0-113-42.abc.plex.direct:32400", "tok", "cid", 99L, audioStreamId = 1L)
        assertEquals(2, capturedContentTypes.size)
        assertTrue(capturedContentTypes.all { it.second == null })

        // 6. CGNAT tier classification, cross-LAN buildImageUrl rejection, and normalizeServerBaseUrl '@' rejection
        assertEquals(PlexRouteTier.WAN, PlexClient.classifyConnectionTier("https://100-64-5-5.abc.plex.direct:32400", "100.64.5.5", local = false))
        assertEquals(PlexRouteTier.TAILSCALE, PlexClient.classifyConnectionTier("https://100-64-5-5.abc.plex.direct:32400", "100.64.5.5", local = true))
        assertEquals(PlexRouteTier.TAILSCALE, PlexClient.classifyConnectionTier("https://nas.tailnet.ts.net:32400", "100.64.5.5", local = false))

        assertEquals(
            "",
            PlexClient.buildImageUrl("http://192.168.0.50:32400", "http://192.168.0.1:80/admin.png", token = "tok"),
        )
        assertEquals(
            "",
            PlexClient.buildImageUrl("http://192.168.0.50:32400", "http://192.168.0.50:8080/other.png", token = "tok"),
        )
        assertEquals(
            "http://192.168.0.50:32400/thumb.png",
            PlexClient.buildImageUrl("http://192.168.0.50:32400", "http://192.168.0.50:32400/thumb.png", token = "tok"),
        )
        assertFailsWith<IllegalArgumentException> {
            PlexClient.normalizeServerBaseUrl("https://@192.168.0.50:32400")
        }
        Unit
    }

    // =========================================================================
    // P1-34 & P2-33: Jellyfin bitrate cap DirectPlay, TranscodingProfiles audio,
    //                case-insensitive auth strip, unmasked supportsDirectStream,
    //                itemCache TTL, cross-host redirect reject, segment short-circuit,
    //                empty-body Content-Type, normalizeServerUrl '@' reject
    // =========================================================================

    @Test
    fun p1_34_p2_33_jellyfinBitrateCapDirectPlayAudioPolicyAuthStripCacheTtlRedirectSegmentsAndEmptyBody() = runTest {
        // 1. Case-insensitive auth query param stripping
        val stripped = JellyfinClient.resolveSafeSameOriginPath(
            "https://jf.example.com",
            "/Videos/i1/master.m3u8?PlaySessionId=ps1&API_KEY=sec1&apiKey=sec2&X-Emby-Token=sec3&Token=sec4",
        )
        assertEquals("https://jf.example.com/Videos/i1/master.m3u8?PlaySessionId=ps1", stripped)

        // 2. TranscodingProfiles.AudioCodec respects ffmpegAudioAvailable & Bluetooth
        val btCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = setOf("ac3", "eac3"),
            bluetoothAudioActive = true,
        )
        val payloadJson = json.parseToJsonElement(
            JellyfinClient.buildPlaybackInfoPayload(
                userId = "u1",
                maxStreamingBitrateBps = 20_000_000,
                enableDirectPlay = true,
                deviceCapabilities = btCaps,
                ffmpegAudioAvailable = false,
            ),
        ).jsonObject
        val txProfile = payloadJson["DeviceProfile"]!!.jsonObject["TranscodingProfiles"]!!.jsonArray.first().jsonObject
        val txAudio = txProfile["AudioCodec"]!!.jsonPrimitive.content.split(",").toSet()
        assertFalse("ac3" in txAudio)
        assertFalse("eac3" in txAudio)
        assertTrue("aac" in txAudio)

        // 3. Cross-host redirect rejected in extractCanonicalBaseUrl & '@' rejected in normalizeServerUrl
        val crossHostUrl = "https://evil.example.com/system/info/public".toParsedHttpUrlOrNull()!!
        assertEquals(
            "https://jf.example.com",
            JellyfinClient.extractCanonicalBaseUrl("https://jf.example.com", crossHostUrl),
        )
        assertFailsWith<IllegalArgumentException> {
            JellyfinClient.normalizeServerUrl("https://@jf.example.com")
        }

        // 4. Bitrate cap keeps EnableDirectPlay=true; low-bitrate -> DIRECT_PLAY, high-bitrate -> single TRANSCODE call,
        //    supportsDirectStream unmasked, itemCache 60s TTL, segment 401/timeout short-circuit, empty-body Content-Type
        val playbackInfoPayloads = CopyOnWriteArrayList<String>()
        val itemFetches = AtomicInteger(0)
        val segmentRequests = CopyOnWriteArrayList<String>()
        val emptyBodyContentTypes = CopyOnWriteArrayList<Pair<String, String?>>()
        var nextSourceBitrate = 3_000_000
        var segmentMode = "401"

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/PlaybackInfo") -> {
                        val b = Buffer()
                        req.body?.writeTo(b)
                        playbackInfoPayloads.add(b.readUtf8())
                        jsonResponse(
                            req, 200,
                            """{"PlaySessionId":"ps-cap","MediaSources":[{
                                "Id":"ms-1","Container":"mkv","Bitrate":$nextSourceBitrate,
                                "SupportsDirectPlay":true,"SupportsDirectStream":true,
                                "DirectStreamUrl":"/Videos/i1/stream.mkv?static=false",
                                "TranscodingUrl":"/Videos/i1/master.m3u8?PlaySessionId=ps-cap&API_KEY=LEAK"
                            }]}""",
                        )
                    }
                    path.startsWith("/Users/u1/Items/item-ttl") -> {
                        val n = itemFetches.incrementAndGet()
                        jsonResponse(req, 200, """{"Id":"item-ttl","Name":"Item #$n","Type":"Movie","Overview":"Has overview","RunTimeTicks":600000000}""")
                    }
                    "/MediaSegments/" in path || "/IntroSkipperSegments" in path || "/Timestamps" in path -> {
                        segmentRequests.add(path)
                        if (segmentMode == "401") {
                            jsonResponse(req, 401, "{}")
                        } else {
                            throw SocketTimeoutException("connect timed out")
                        }
                    }
                    path.endsWith("/Sessions/Logout") || path.endsWith("/Videos/ActiveEncodings") -> {
                        emptyBodyContentTypes.add(req.method to req.body?.contentType()?.toString())
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(204).message("No Content")
                            .body(ByteArray(0).toResponseBody(null)).build()
                    }
                    else -> jsonResponse(req, 404, "{}")
                }
            }
            .build()

        var fakeNowMs = 5_000L
        val client = JellyfinClient(IptvHttpClient(okClient)).apply {
            monotonicNowMs = { fakeNowMs }
        }
        val cfg = JellyfinConfig(enabled = true, serverUrl = "https://jf.example.com", userId = "u1", accessToken = "tok", deviceId = "dev1")

        // 3 Mbps item under 20 Mbps cap -> DIRECT_PLAY, EnableDirectPlay = true, supportsDirectStream = true (unmasked!)
        nextSourceBitrate = 3_000_000
        val lowPlan = client.fetchPlaybackPlanAsync(cfg, "i1", maxBitrateOverrideBps = 20_000_000)
        assertEquals(1, playbackInfoPayloads.size)
        assertEquals(
            true,
            json.parseToJsonElement(playbackInfoPayloads.single()).jsonObject["EnableDirectPlay"]?.jsonPrimitive?.booleanOrNull,
        )
        assertEquals(JellyfinPlayMethod.DIRECT_PLAY, lowPlan.playMethod)
        assertTrue(lowPlan.supportsDirectPlay)
        assertTrue(lowPlan.supportsDirectStream)

        // 30 Mbps item under 20 Mbps cap -> TRANSCODE in a SINGLE PlaybackInfo call (no redundant 20 Mbps LAN retry!)
        playbackInfoPayloads.clear()
        nextSourceBitrate = 30_000_000
        val highPlan = client.fetchPlaybackPlanAsync(cfg, "i1", maxBitrateOverrideBps = 20_000_000)
        assertEquals(1, playbackInfoPayloads.size)
        assertEquals(JellyfinPlayMethod.TRANSCODE, highPlan.playMethod)
        assertFalse("API_KEY" in highPlan.transcodeHlsUrl.orEmpty())

        // itemCache monotonic 60s TTL + forceRefresh
        val it1 = client.fetchItemDetailAsync(cfg, "item-ttl")
        assertEquals("Item #1", it1.name)
        fakeNowMs += 30_000L
        assertEquals("Item #1", client.fetchItemDetailAsync(cfg, "item-ttl").name)
        assertEquals(1, itemFetches.get())
        fakeNowMs += 35_000L
        assertEquals("Item #2", client.fetchItemDetailAsync(cfg, "item-ttl").name)
        assertEquals(2, itemFetches.get())
        assertEquals("Item #3", client.fetchItemDetailAsync(cfg, "item-ttl", forceRefresh = true).name)
        assertEquals(3, itemFetches.get())

        // fetchMediaSegments short-circuits on 401 and on timeout (only 1 request each, never probes 3 endpoints)
        segmentMode = "401"
        segmentRequests.clear()
        assertTrue(client.fetchMediaSegments(cfg, "ep-1").isEmpty())
        assertEquals(1, segmentRequests.size)

        segmentMode = "timeout"
        segmentRequests.clear()
        assertTrue(client.fetchMediaSegments(cfg, "ep-1").isEmpty())
        assertEquals(1, segmentRequests.size)

        // Empty-body POST (logoutAsync) & DELETE (stopActiveTranscodeAsync) omit Content-Type
        client.logoutAsync(cfg)
        client.stopActiveTranscodeAsync(cfg, "ps-cap")
        assertEquals(2, emptyBodyContentTypes.size)
        assertTrue(emptyBodyContentTypes.all { it.second == null })
    }

    // =========================================================================
    // P2-18: PlexServerDirectory SAX XXE/DOCTYPE defense-in-depth
    // =========================================================================

    @Test
    fun p2_18_plexServerDirectoryRejectsDoctypeXxe() {
        val xxeXml = """<!DOCTYPE foo [<!ENTITY xxe "pwned">]><MediaContainer><Server machineIdentifier="id-1" owned="1"/></MediaContainer>"""
        assertTrue(parseOwnedPlexServerIds(xxeXml).isEmpty())

        val validXml = """<MediaContainer><Server machineIdentifier="id-1" owned="1"/><Server machineIdentifier="id-2" owned="0"/></MediaContainer>"""
        assertEquals(setOf("id-1"), parseOwnedPlexServerIds(validXml))
    }
}
