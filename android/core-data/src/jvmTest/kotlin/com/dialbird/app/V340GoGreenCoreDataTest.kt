package com.dialbird.app

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.platformIsTransientSyncStreamAbort
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDecision
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import okio.Path.Companion.toPath
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import java.io.EOFException
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V340GoGreenCoreDataTest {

    // -------------------------------------------------------------------------
    // B049: PlexPlaybackPlanner must NEVER substitute activeRoute.smbPath on unmapped parts
    // -------------------------------------------------------------------------
    @Test
    fun plexPlaybackPlannerNeverSubstitutesUnmappedRouteSmbPath() = runTest {
        val planner = PlexPlaybackPlanner { _, _, _ ->
            PlexTranscodeDecision(videoDecision = "copy")
        }
        val config = PlexConfig(
            enabled = true,
            accountToken = "tok-1",
            clientIdentifier = "cid-1",
            allowSmbDirectPath = true,
            smbHostOverride = "192.168.0.50",
            smbUsername = "smbuser",
            smbPassword = "smbpass",
            smbPathMappings = listOf(
                PlexSmbPathMapping(serverPathPrefix = "/movies", smbShare = "Movies"),
            ),
            preferredPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
        )
        val probeRouteWithWrongSmb = PlexEndpointProbeResult(
            baseUrl = "https://192-168-0-50.abc.plex.direct:32400",
            tier = PlexRouteTier.LAN_SMB,
            machineIdentifier = "srv-1",
            smbPath = "smb://192.168.0.50/OtherShare/unrelated.mkv",
            smbShare = "OtherShare",
            smbRelativePath = "unrelated.mkv",
        )

        val unmappedPart = PlexMediaPart(
            id = 10L,
            key = "/library/parts/10/file.mkv",
            file = "/tvshows/Show/ep1.mkv",
            container = "mkv",
        )
        val unmappedItem = PlexMediaItem(
            ratingKey = "100",
            key = "/library/metadata/100",
            type = "episode",
            title = "Unmapped Ep",
            media = listOf(PlexMediaVersion(id = 1L, container = "mkv", parts = listOf(unmappedPart))),
        )

        val unmappedPlan = planner.planPlayback(
            config = config,
            item = unmappedItem,
            part = unmappedPart,
            route = probeRouteWithWrongSmb,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
        )
        assertEquals(PlexRouteTier.LAN_HTTP, unmappedPlan.routeTier)
        assertNull(unmappedPlan.smbPath)
        assertTrue(unmappedPlan.primaryUrl.startsWith("https://192-168-0-50.abc.plex.direct:32400/library/parts/10/file.mkv"))
        assertNull(unmappedPlan.fallbackUrl)

        val mappedPart = PlexMediaPart(
            id = 20L,
            key = "/library/parts/20/file.mkv",
            file = "/movies/Action/Hero.mkv",
            container = "mkv",
        )
        val mappedItem = PlexMediaItem(
            ratingKey = "200",
            key = "/library/metadata/200",
            type = "movie",
            title = "Mapped Movie",
            media = listOf(PlexMediaVersion(id = 2L, container = "mkv", parts = listOf(mappedPart))),
        )
        val mappedPlan = planner.planPlayback(
            config = config,
            item = mappedItem,
            part = mappedPart,
            route = probeRouteWithWrongSmb,
            modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
        )
        assertEquals(PlexRouteTier.LAN_SMB, mappedPlan.routeTier)
        assertEquals("plexsmb://Movies/Action/Hero.mkv", mappedPlan.smbPath)
        assertEquals("plexsmb://Movies/Action/Hero.mkv", mappedPlan.primaryUrl)
    }

    // -------------------------------------------------------------------------
    // A06: ConcurrentDownloadCoordinator serializes same key & allows distinct keys
    // -------------------------------------------------------------------------
    @Test
    fun concurrentDownloadCoordinatorSerializesSameKeyAndAllowsDistinctKeys() = runBlocking {
        val activeSameKey = AtomicInteger(0)
        val maxSameKey = AtomicInteger(0)
        val sharedJobs = List(4) {
            async(Dispatchers.Default) {
                ConcurrentDownloadCoordinator.withClaim("/dir|dup_id") {
                    val concurrent = activeSameKey.incrementAndGet()
                    maxSameKey.updateAndGet { prev -> maxOf(prev, concurrent) }
                    delay(40)
                    activeSameKey.decrementAndGet()
                    it
                }
            }
        }
        val results = sharedJobs.awaitAll()
        assertEquals(listOf(0, 1, 2, 3), results)
        assertEquals(1, maxSameKey.get())

        val barrierAEntered = CompletableDeferred<Unit>()
        val barrierBEntered = CompletableDeferred<Unit>()
        withTimeout(5_000) {
            val j1 = async(Dispatchers.Default) {
                ConcurrentDownloadCoordinator.withClaim("/dir|id_alpha") {
                    barrierAEntered.complete(Unit)
                    barrierBEntered.await()
                    "A"
                }
            }
            val j2 = async(Dispatchers.Default) {
                ConcurrentDownloadCoordinator.withClaim("/dir|id_beta") {
                    barrierBEntered.complete(Unit)
                    barrierAEntered.await()
                    "B"
                }
            }
            assertEquals("A" to "B", j1.await() to j2.await())
        }
    }

    // -------------------------------------------------------------------------
    // B016 / B017: 206 Content-Range total mismatch, truncated 200 payload, sidecar cleanup
    // -------------------------------------------------------------------------
    @Test
    fun vodDownloadManagerRejects206TotalMismatchTruncatedPayloadAndCleansSidecars() = runTest {
        val fs = FakeFileSystem()
        val downloadsDir = "/downloads".toPath()
        fs.createDirectories(downloadsDir)
        val dao = GoGreenFakeVodDownloadDao()

        // 1. 206 Content-Range total mismatch triggers fresh byte-0 restart
        val expectedFull = "FULL_PAYLOAD_1234567890".encodeToByteArray()
        val seenRanges = ArrayList<String?>()
        val callCount = AtomicInteger(0)
        val mismatchMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            streamOpener = { url, _, headers, _ ->
                seenRanges.add(headers["Range"])
                if (callCount.getAndIncrement() == 0) {
                    HttpBufferedResponse(
                        source = Buffer().writeUtf8("PART2"),
                        code = 206,
                        finalUrl = url,
                        contentRangeHeader = "bytes 5-9/999",
                        etagHeader = "\"etag-a\"",
                    )
                } else {
                    HttpBufferedResponse(
                        source = Buffer().write(expectedFull),
                        code = 200,
                        finalUrl = url,
                        contentLength = expectedFull.size.toLong(),
                        etagHeader = "\"etag-b\"",
                    )
                }
            },
        )
        val mismatchEntry = mismatchMgr.enqueue(
            downloadId = "b016_total",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m1",
            title = "Mismatch",
            streamRef = "https://cdn.example.com/mismatch.mp4",
        )
        val mismatchTarget = mismatchEntry.localPath.toPath()
        val mismatchPart = mismatchMgr.partPathFor(mismatchTarget)
        val mismatchCkpt = mismatchMgr.checkpointPathFor(mismatchTarget)
        fs.write(mismatchPart) { writeUtf8("HELLO") }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            mismatchCkpt,
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"etag-a\"", totalBytes = 10L),
        )
        val restarted = mismatchMgr.download(
            downloadId = "b016_total",
            request = ResolvedPlaybackRequest(url = "https://cdn.example.com/mismatch.mp4", userAgent = StreamUrlResolver.DEFAULT_USER_AGENT),
        )
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, restarted.status)
        assertEquals(listOf("bytes=5-", null), seenRanges)
        assertEquals(expectedFull.decodeToString(), fs.read(mismatchTarget) { readUtf8() })

        // 2. Truncated 200 response fails cleanly without promoting target file
        val truncMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(
                    source = Buffer().writeUtf8("SHORT"),
                    code = 200,
                    finalUrl = url,
                    contentLength = 25L,
                )
            },
        )
        val truncEntry = truncMgr.enqueue(
            downloadId = "b016_trunc",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m2",
            title = "Truncated",
            streamRef = "https://cdn.example.com/trunc.mp4",
        )
        val truncRes = truncMgr.download(
            downloadId = "b016_trunc",
            request = ResolvedPlaybackRequest(url = "https://cdn.example.com/trunc.mp4", userAgent = StreamUrlResolver.DEFAULT_USER_AGENT),
        )
        assertEquals(VodDownloadEntity.STATUS_FAILED, truncRes.status)
        assertTrue(truncRes.errorDetail.contains("Incomplete", ignoreCase = true))
        assertFalse(fs.exists(truncEntry.localPath.toPath()))

        // 3. B017: cancel(deleteRecord = true) deletes .part, .ckpt, target, sibling sidecars & poster inside downloadsDir
        val subPath = mismatchMgr.resolveSafeSiblingPath("clean_b017", "sub_1", "srt")
        val posterPath = mismatchMgr.resolveSafeSiblingPath("clean_b017", "poster", "jpg")
        val unrelatedPath = mismatchMgr.resolveSafeSiblingPath("other_item", "sub_1", "srt")
        fs.write(subPath) { writeUtf8("1\n00:00:01,000 --> 00:00:02,000\nHi\n") }
        fs.write(posterPath) { writeUtf8("JPG") }
        fs.write(unrelatedPath) { writeUtf8("KEEP") }

        val cleanEntry = mismatchMgr.enqueue(
            downloadId = "clean_b017",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "99",
            title = "CleanupTest",
            streamRef = "https://cdn.example.com/clean.mp4",
            posterUrl = posterPath.toString(),
            subtitleSidecarsJson = """[{"streamId":1,"codec":"srt","url":"${subPath}"}]""",
        )
        val cleanTarget = cleanEntry.localPath.toPath()
        fs.write(cleanTarget) { writeUtf8("VIDEO") }
        fs.write(mismatchMgr.partPathFor(cleanTarget)) { writeUtf8("PART") }
        fs.write(mismatchMgr.checkpointPathFor(cleanTarget)) { writeUtf8("{}") }

        mismatchMgr.cancel("clean_b017", deleteRecord = true)
        assertNull(dao.getById("clean_b017"))
        assertFalse(fs.exists(cleanTarget))
        assertFalse(fs.exists(mismatchMgr.partPathFor(cleanTarget)))
        assertFalse(fs.exists(mismatchMgr.checkpointPathFor(cleanTarget)))
        assertFalse(fs.exists(subPath))
        assertFalse(fs.exists(posterPath))
        assertTrue(fs.exists(unrelatedPath), "Sidecars belonging to other downloads must remain intact")
    }

    // -------------------------------------------------------------------------
    // A02 / B055: OfflineDownloadMetadataCodec + scoped Jellyfin download IDs
    // -------------------------------------------------------------------------
    @Test
    fun offlineDownloadMetadataCodecAndScopedJellyfinIdRoundTripAndIsolate() {
        val markers = listOf(PlexMarker(type = "intro", startTimeOffsetMs = 12_000L, endTimeOffsetMs = 42_000L))
        val encoded = OfflineDownloadMetadataCodec.encode(
            markers = markers,
            contentRating = "TV-MA",
            ratingKnown = true,
            serverIdentity = OfflineDownloadMetadataCodec.canonicalizeServerUrl("https://JF.Example.COM:8920/"),
            userIdentity = "user-alpha",
        )
        val decoded = OfflineDownloadMetadataCodec.decode(encoded)
        assertEquals(1, decoded.markers.size)
        assertEquals("intro", decoded.markers[0].type)
        assertEquals("TV-MA", decoded.contentRating)
        assertTrue(decoded.ratingKnown)
        assertEquals("https://jf.example.com:8920", decoded.serverIdentity)
        assertEquals("user-alpha", decoded.userIdentity)

        val legacyArray = """[{"type":"credits","startTimeOffsetMs":100000,"endTimeOffsetMs":120000}]"""
        val legacyDecoded = OfflineDownloadMetadataCodec.decode(legacyArray)
        assertEquals(1, legacyDecoded.markers.size)
        assertFalse(legacyDecoded.ratingKnown)
        assertEquals("", legacyDecoded.contentRating)
        assertEquals("", legacyDecoded.serverIdentity)
        assertEquals("", legacyDecoded.userIdentity)

        val invalidDecoded = OfflineDownloadMetadataCodec.decode("{not-valid-json")
        assertFalse(invalidDecoded.ratingKnown)
        assertTrue(invalidDecoded.markers.isEmpty())

        val ipv6Server = "https://[2001:db8::1]:8920/Jellyfin"
        val ipv6Identity = OfflineDownloadMetadataCodec.canonicalizeServerUrl(ipv6Server)
        assertEquals(ipv6Server, ipv6Identity)
        assertEquals(ipv6Identity, OfflineDownloadMetadataCodec.canonicalizeServerUrl(ipv6Identity))
        assertNotEquals(ipv6Identity, OfflineDownloadMetadataCodec.canonicalizeServerUrl("https://[2001:db8::1:8920]/Jellyfin"))
        assertEquals("", OfflineDownloadMetadataCodec.canonicalizeServerUrl("https://[invalid/path"))

        val idUser1 = VodDownloadManager.buildScopedJellyfinDownloadId(
            profileId = "default",
            serverUrl = "https://JF.Example.com:8920/",
            userId = "u1",
            itemKind = "jellyfin_movie",
            itemId = "item-7",
        )
        val idUser1Normalized = VodDownloadManager.buildScopedJellyfinDownloadId(
            profileId = "default",
            serverUrl = "https://jf.example.com:8920",
            userId = "u1",
            itemKind = "jellyfin_movie",
            itemId = "item-7",
        )
        val idUser2 = VodDownloadManager.buildScopedJellyfinDownloadId(
            profileId = "default",
            serverUrl = "https://jf.example.com:8920",
            userId = "u2",
            itemKind = "jellyfin_movie",
            itemId = "item-7",
        )
        val idOtherServer = VodDownloadManager.buildScopedJellyfinDownloadId(
            profileId = "default",
            serverUrl = "https://jf-other.example.com:8920",
            userId = "u1",
            itemKind = "jellyfin_movie",
            itemId = "item-7",
        )
        assertEquals(idUser1, idUser1Normalized)
        assertNotEquals(idUser1, idUser2)
        assertNotEquals(idUser1, idOtherServer)
    }

    @Test
    fun webDavSyncTransportIgnoresWeakEtagsAndSendsOnlyStrongIfMatch() = runTest {
        val seenWriteHeaders = ArrayList<Map<String, String>>()
        val nextGetEtag = AtomicInteger(0)
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                when (spec.method) {
                    "GET" -> {
                        val headerVal = when (nextGetEtag.getAndIncrement()) {
                            0 -> """W/"weak-etag-1""""
                            1 -> """w/"weak-lower-2""""
                            else -> """"strong-etag-3""""
                        }
                        HttpRawResponse(
                            code = 200,
                            finalUrl = spec.url,
                            bodyBytes = """{"ok":true}""".encodeToByteArray(),
                            headers = mapOf("ETag" to listOf(headerVal)),
                        )
                    }
                    "MKCOL" -> HttpRawResponse(201, spec.url, ByteArray(0), "")
                    "PUT" -> {
                        seenWriteHeaders.add(spec.headers)
                        HttpRawResponse(204, spec.url, ByteArray(0), "")
                    }
                    else -> HttpRawResponse(500, spec.url, ByteArray(0), "")
                }
            },
        )
        val cfg = UserSyncConfig(
            webDavBaseUrl = "https://203.0.113.20/dav",
            webDavUsername = "syncuser",
            webDavPassword = "syncpass",
        )

        val rWeakUpper = transport.readTextWithEtag(cfg, "profiles/sync.json")
        assertNull(rWeakUpper.etag)
        val rWeakLower = transport.readTextWithEtag(cfg, "profiles/sync.json")
        assertNull(rWeakLower.etag)
        val rStrong = transport.readTextWithEtag(cfg, "profiles/sync.json")
        assertEquals(""""strong-etag-3"""", rStrong.etag)

        transport.writeText(cfg, "profiles/sync.json", "{}", expectedEtag = """W/"weak-etag-1"""")
        transport.writeText(cfg, "profiles/sync.json", "{}", expectedEtag = """w/"weak-lower-2"""")
        transport.writeText(cfg, "profiles/sync.json", "{}", expectedEtag = """"strong-etag-3"""")

        assertEquals(3, seenWriteHeaders.size)
        assertFalse("If-Match" in seenWriteHeaders[0])
        assertFalse("If-Match" in seenWriteHeaders[1])
        assertEquals(""""strong-etag-3"""", seenWriteHeaders[2]["If-Match"])
    }

    @Test
    fun vodDownloadAndPlexTranscodePauseMidTransferAndOnResumeWhenWifiLost() = runTest {
        val fs = FakeFileSystem()
        val downloadsDir = "/wifi-dl".toPath()
        fs.createDirectories(downloadsDir)
        val dao = GoGreenFakeVodDownloadDao()
        val wifiConnected = AtomicBoolean(true)

        val manager = VodDownloadManager(
            dao = dao,
            downloadsDir = downloadsDir,
            fileSystem = fs,
            isWifiConnected = { wifiConnected.get() },
            streamOpener = { url, _, _, _ ->
                // Multi-chunk stream: first read succeeds while Wi-Fi is on and drops Wi-Fi before second read
                val firstChunkDone = AtomicBoolean(false)
                val twoChunkSource = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return if (!firstChunkDone.getAndSet(true)) {
                            val bytes = ByteArray(16_384) { 0x41 }
                            sink.write(bytes)
                            bytes.size.toLong()
                        } else {
                            wifiConnected.set(false)
                            val bytes = ByteArray(16_384) { 0x42 }
                            sink.write(bytes)
                            bytes.size.toLong()
                        }
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() {}
                }.buffer()
                HttpBufferedResponse(
                    source = twoChunkSource,
                    code = 200,
                    finalUrl = url,
                    contentLength = 128_000L,
                )
            },
        )
        manager.enqueue(
            downloadId = "dl_wifi_mid",
            sourceId = "src-1",
            itemKind = "iptv_movie",
            itemId = "m1",
            title = "Wifi Drop Movie",
            streamRef = "https://203.0.113.20/vod/m1.mp4",
        )
        val req = ResolvedPlaybackRequest(
            url = "https://203.0.113.20/vod/m1.mp4",
            userAgent = "DialbirdTest/3.4",
            allowPrivateLan = false,
        )
        val pausedMid = manager.download("dl_wifi_mid", req, wifiOnly = true)
        assertEquals(VodDownloadEntity.STATUS_PAUSED, pausedMid.status)
        assertEquals(VodDownloadManager.ERR_WIFI_REQUIRED, pausedMid.errorDetail)

        val resumedWhileOffline = manager.resume("dl_wifi_mid", req, wifiOnly = true)
        assertEquals(VodDownloadEntity.STATUS_PAUSED, resumedWhileOffline.status)
        assertEquals(VodDownloadManager.ERR_WIFI_REQUIRED, resumedWhileOffline.errorDetail)

        // PlexTranscodeDownloader mid-segment Wi-Fi drop pauses with ERR_WIFI_REQUIRED
        wifiConnected.set(true)
        val stopCalls = CopyOnWriteArrayList<String>()
        val okClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.20"))
            },
            defaultAllowPrivateLan = false,
        ).newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if ("/video/:/transcode/universal/stop" in url) stopCalls.add(url)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val transcodeDownloader = PlexTranscodeDownloader(
            dao = dao,
            downloadsDir = downloadsDir,
            plexClient = PlexClient(IptvHttpClient(okClient)),
            fileSystem = fs,
            isWifiConnected = { wifiConnected.get() },
            initialPollDelayMs = 0L,
            maxPollDelayMs = 0L,
            textFetcher = { url, _, _ ->
                """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.0,
                ${url.substringBeforeLast('/')}/seg0.ts
                #EXTINF:4.0,
                ${url.substringBeforeLast('/')}/seg1.ts
                #EXT-X-ENDLIST
                """.trimIndent()
            },
            streamOpener = { url, _, _, _ ->
                wifiConnected.set(false)
                HttpBufferedResponse(
                    source = Buffer().write(ByteArray(512) { 0x47 }),
                    code = 200,
                    finalUrl = url,
                    contentLength = 512L,
                )
            },
        )
        val item = PlexMediaItem(
            ratingKey = "77",
            key = "/library/metadata/77",
            type = "movie",
            title = "Transcode Wifi Movie",
            media = listOf(
                PlexMediaVersion(
                    id = 1L,
                    container = "mkv",
                    parts = listOf(PlexMediaPart(id = 2L, key = "/library/parts/2/file.mkv", container = "mkv")),
                ),
            ),
        )
        val cfg = PlexConfig(enabled = true, serverAccessToken = "srv-tok", clientIdentifier = "cid-1")
        transcodeDownloader.enqueue(
            downloadId = "dl_tx_wifi",
            item = item,
            mode = PlexDownloadMode.TRANSCODED_720P_4M,
            baseUrl = "https://203.0.113.20:32400",
            token = "srv-tok",
        )
        val txPaused = transcodeDownloader.downloadTranscoded(
            downloadId = "dl_tx_wifi",
            item = item,
            mode = PlexDownloadMode.TRANSCODED_720P_4M,
            config = cfg,
            baseUrl = "https://203.0.113.20:32400",
            routeTier = PlexRouteTier.WAN,
            wifiOnly = true,
        )
        assertEquals(VodDownloadEntity.STATUS_PAUSED, txPaused.status)
        assertEquals(VodDownloadManager.ERR_WIFI_REQUIRED, txPaused.errorDetail)
        assertTrue(stopCalls.isNotEmpty(), "PlexTranscodeDownloader must stop QSV transcode session on pause")
    }

    @Test
    fun plexSmartDownloadManagerFailsClosedWithBlankHomeUserAndTrackedUsers() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-smart-failclosed-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tempDir, "test.db"))
        val dlDir = File(tempDir, "dl").apply { mkdirs() }
        val requests = CopyOnWriteArrayList<String>()
        val okClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.20"))
            },
            defaultAllowPrivateLan = false,
        ).newBuilder()
            .addInterceptor { chain ->
                requests.add(chain.request().url.toString())
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"MediaContainer":{"Metadata":[]}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", plexHomeUserUuid = null))
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    serverMachineId = "srv-1",
                    seriesRatingKey = "show-9",
                    seriesTitle = "Show",
                    keepNextUnwatchedCount = 2,
                    wifiOnly = false,
                    enabled = true,
                ),
            )
            val smart = PlexSmartDownloadManager(
                db = db,
                plexClient = PlexClient(IptvHttpClient(okClient)),
                downloadsDir = dlDir.absolutePath.toPath(),
                isWifiConnected = { true },
            )
            val trackedBlankCfg = PlexConfig(
                accountToken = "acct",
                enabled = true,
                serverAccessToken = "owner-srv-tok",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "",
                homeUserTokens = mapOf("u-owner" to "owner-home-tok", "u-kid" to "kid-tok"),
                serverMachineId = "srv-1",
            )
            assertTrue(trackedBlankCfg.isConfigured)
            assertTrue(trackedBlankCfg.hasTrackedHomeUsers)
            val res = smart.evaluateAndSync(
                config = trackedBlankCfg,
                baseUrl = "https://203.0.113.20:32400",
                routeTier = PlexRouteTier.WAN,
            )
            assertEquals(0, res.enqueuedCount)
            assertTrue(requests.isEmpty(), "Blank activeHomeUserUuid with tracked home users must fail closed with zero fetches: $requests")
            smart.evaluateAndSync(
                config = trackedBlankCfg.copy(activeHomeUserUuid = "u-owner"),
                baseUrl = "https://203.0.113.20:32400",
                routeTier = PlexRouteTier.WAN,
            )
            assertTrue(requests.any { "/library/metadata/show-9/allLeaves" in it })
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stalkerPortalResetsConnectedStateWhenReauthDeclined() = runBlocking {
        val actions = CopyOnWriteArrayList<String>()
        val declineAuth = AtomicBoolean(false)
        val okClient = IptvHttpClient.createGuardedClient(
            upstreamDns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.30"))
            },
            defaultAllowPrivateLan = false,
        ).newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url
                val action = url.queryParameter("action") ?: "do_auth"
                actions.add(action)
                val body = when (action) {
                    "handshake" -> """{"js":{"token":"tok-1"}}"""
                    "do_auth" -> if (declineAuth.get()) """{"js":{"status":false}}""" else """{"js":{"status":true}}"""
                    "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                    else -> """{"js":{}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val portal = StalkerPortal(
            secrets = SourceSecrets(
                portalUrl = "https://portal.example.com/portal.php",
                portalMac = "00:1A:79:11:22:33",
                portalUser = "u1",
                portalPassword = "p1",
            ),
            agent = "DialbirdTest/3.4",
            httpClient = IptvHttpClient(okClient),
        )
        // Initial connection marks portal connected; ensureConnectedAsync() reuses without another handshake
        portal.connectAsync()
        val handshakesAfterFirst = actions.count { it == "handshake" }
        assertEquals(1, handshakesAfterFirst)
        portal.ensureConnectedAsync()
        assertEquals(1, actions.count { it == "handshake" })

        // Subsequent reconnect fails do_auth after handshake -> connectedRef must reset to false
        declineAuth.set(true)
        assertFailsWith<IOException> { portal.connectAsync() }
        val handshakesAfterFailedReconnect = actions.count { it == "handshake" }
        assertEquals(2, handshakesAfterFailedReconnect)

        // ensureConnectedAsync must NOT treat the prior session as connected -> attempts fresh handshake
        declineAuth.set(false)
        portal.ensureConnectedAsync()
        assertEquals(3, actions.count { it == "handshake" })
    }

    @Test
    fun syncPersistsPass1ChannelCountImmediatelyEvenWhenPass2EpgFails() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-pass1-count-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val src = PlaylistSourceEntity(
                id = "src_pass1",
                name = "Strong",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    src.id,
                    SourceSecrets(
                        playlistUrl = "https://cdn.example.com/playlist.m3u",
                        epgUrl = "https://cdn.example.com/epg.xml",
                    ),
                )
            }
            val midSyncChannelCount = AtomicInteger(-1)
            val midSyncReadCount = AtomicInteger(-1)
            val okClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.41"))
                },
                defaultAllowPrivateLan = false,
            ).newBuilder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    when {
                        path.endsWith("/playlist.m3u") -> {
                            val body = """
                                #EXTM3U
                                #EXTINF:-1 tvg-id="espn.us" group-title="Sports",ESPN HD
                                https://cdn.example.com/live/espn.ts
                                #EXTINF:-1 tvg-id="cnn.us" group-title="News",CNN HD
                                https://cdn.example.com/live/cnn.ts
                            """.trimIndent()
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(body.toResponseBody("application/x-mpegURL".toMediaType()))
                                .build()
                        }
                        path.endsWith("/epg.xml") -> {
                            // Verify Pass-1 lastSyncChannelCount is already committed before Pass-2 EPG completes/fails.
                            val row = runBlocking { db.playlistSourceDao().getById(src.id) }
                            midSyncChannelCount.set(row?.lastSyncChannelCount ?: -1)
                            midSyncReadCount.set(row?.lastSyncReadCount ?: -1)
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(503)
                                .message("Service Unavailable")
                                .body("unavailable".toResponseBody("text/plain".toMediaType()))
                                .build()
                        }
                        else -> Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("Not Found")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                }
                .build()
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(okClient))
            val summary = repo.syncAllEnabledSources()
            assertEquals(2, midSyncChannelCount.get())
            assertEquals(2, midSyncReadCount.get())
            assertTrue(summary.errorMessages.isNotEmpty())
            val persisted = db.playlistSourceDao().getById(src.id)!!
            assertEquals(2, persisted.lastSyncChannelCount)
            assertTrue(persisted.lastSyncError.isNotBlank())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun transientStreamAbortRetriesSucceedWhileConnectErrorsFailFastWithRedactedDetail(): Unit = runBlocking {
        // 1) Classifier boundaries
        assertTrue(platformIsTransientSyncStreamAbort(SocketException("Software caused connection abort")))
        assertTrue(platformIsTransientSyncStreamAbort(EOFException("unexpected end of stream")))
        assertFalse(platformIsTransientSyncStreamAbort(ConnectException("Failed to connect")))
        assertFalse(platformIsTransientSyncStreamAbort(UnknownHostException("bad.host")))
        assertFalse(platformIsTransientSyncStreamAbort(SSLException("handshake failed")))

        val dir = Files.createTempDirectory("dialbird-gogreen-retry-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val attempts = AtomicInteger(0)
            var mode = "RETRY_ONCE_THEN_OK"
            val src = PlaylistSourceEntity(
                id = "src_retry",
                name = "Dream4k",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    src.id,
                    SourceSecrets(
                        playlistUrl = "https://cdn.example.com/secretToken99/playlist.m3u",
                        epgUrl = "",
                    ),
                )
            }
            val okClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.42"))
                },
                defaultAllowPrivateLan = false,
            ).newBuilder()
                .addInterceptor { chain ->
                    val n = attempts.incrementAndGet()
                    when (mode) {
                        "RETRY_ONCE_THEN_OK" -> if (n == 1) {
                            throw SocketException("Software caused connection abort")
                        } else {
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(
                                    """
                                    #EXTM3U
                                    #EXTINF:-1 tvg-id="espn.us",ESPN
                                    https://cdn.example.com/live/espn.ts
                                    """.trimIndent().toResponseBody("application/x-mpegURL".toMediaType()),
                                )
                                .build()
                        }
                        "ALWAYS_SOCKET_ABORT" -> throw SocketException(
                            "Software caused connection abort for https://cdn.example.com/secretToken99/playlist.m3u",
                        )
                        else -> throw ConnectException("Failed to connect to host")
                    }
                }
                .build()
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = IptvHttpClient(okClient))

            // 2) Single transient abort recovers automatically on retry
            val recoverErr = repo.syncSingleSource(src.id)
            assertNull(recoverErr)
            assertEquals(2, attempts.get())
            assertEquals(1, db.channelDao().countVisibleForSource(src.id))

            // 3) Exhausted transient aborts attempt 3 times (initial + 2 retries) and redact secret URL/token
            attempts.set(0)
            mode = "ALWAYS_SOCKET_ABORT"
            val exhaustedErr = repo.syncSingleSource(src.id)!!
            assertEquals(3, attempts.get())
            assertTrue(exhaustedErr.contains("Software caused connection abort"), "Expected connection abort detail in: $exhaustedErr")
            assertFalse(exhaustedErr.contains("secretToken99"), "Secret token leaked in: $exhaustedErr")

            // 4) Non-transient ConnectException fails immediately without retrying
            attempts.set(0)
            mode = "CONNECT_EXCEPTION"
            val connectErr = repo.syncSingleSource(src.id)!!
            assertEquals(1, attempts.get())
            assertTrue(connectErr.contains("Failed to connect"), "Expected connect failure in: $connectErr")
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun syncEpgOnlyPreservesExistingLastSyncErrorWhenZeroChannelSourceHasNoEpgUrl(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-epg-preserve-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val originalErr = "Connection failed (Software caused connection abort)"
            val src = PlaylistSourceEntity(
                id = "src_err_0",
                name = "Dream4k",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
                lastSyncChannelCount = 0,
                lastSyncError = originalErr,
            )
            db.playlistSourceDao().upsert(src)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    src.id,
                    SourceSecrets(playlistUrl = "https://cdn.example.com/playlist.m3u", epgUrl = ""),
                )
            }
            val repo = SyncRepository(db = db, secretProvider = secrets)
            repo.syncEpgOnlyEnabledSources()
            val after = db.playlistSourceDao().getById(src.id)!!
            assertEquals(originalErr, after.lastSyncError)
        } finally {
            db.close()
            dir.deleteRecursively()
            Unit
        }
    }

    @Test
    fun xtreamSyncVodAndEpgRotateAcrossFallbackHostsAndRedactSecrets(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-xtream-fallback-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val hitUrls = CopyOnWriteArrayList<String>()
            var failAllHosts = false
            val src = PlaylistSourceEntity(
                id = "src_xt_multi",
                name = "MultiHostXC",
                sourceType = SourceType.XTREAM.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            val rawSecrets = SourceSecrets(
                xtreamBaseUrl = "https://host0.example.com/",
                xtreamBackupBaseUrl = "https://host1.example.com/",
                xtreamFallbackBaseUrls = listOf(
                    "https://host2.example.com/",
                    "https://host1.example.com",
                    "https://host3.example.com:8443/",
                ),
                xtreamUsername = "u_secret",
                xtreamPassword = "p_secret",
            )
            val secrets = InMemorySecretStore().apply { setSecrets(src.id, rawSecrets) }

            assertEquals(
                listOf(
                    "https://host0.example.com",
                    "https://host1.example.com",
                    "https://host2.example.com",
                    "https://host3.example.com:8443",
                ),
                StreamUrlResolver.resolveXtreamBaseCandidates(rawSecrets),
            )
            assertEquals(
                "https://host2.example.com/live/u_secret/p_secret/101.ts",
                StreamUrlResolver.resolveStreamRefAtDnsIndex("xtream:live:101.ts", rawSecrets, backupDnsIndex = 2),
            )
            assertEquals(
                "https://host3.example.com:8443/live/u_secret/p_secret/101.ts",
                StreamUrlResolver.resolveStreamRefAtDnsIndex("xtream:live:101.ts", rawSecrets, backupDnsIndex = 3),
            )
            assertTrue(
                ConfigBackupCodec.containsSensitiveSecrets(
                    """{"xtreamFallbackBaseUrls":["https://host2.example.com"]}""",
                ),
            )

            val nowSec = System.currentTimeMillis() / 1000L
            fun formatXmltvUtc(epochSec: Long): String {
                val zdt = java.time.Instant.ofEpochSecond(epochSec).atZone(java.time.ZoneOffset.UTC)
                return "%04d%02d%02d%02d%02d%02d +0000".format(
                    zdt.year,
                    zdt.monthValue,
                    zdt.dayOfMonth,
                    zdt.hour,
                    zdt.minute,
                    zdt.second,
                )
            }
            val epgStartStr = formatXmltvUtc(nowSec - 1800L)
            val epgStopStr = formatXmltvUtc(nowSec + 3600L)
            val okClient = IptvHttpClient.createGuardedClient(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String) = listOf(InetAddress.getByName("203.0.113.42"))
                },
                defaultAllowPrivateLan = false,
            ).newBuilder()
                .addInterceptor { chain ->
                    val urlStr = chain.request().url.toString()
                    hitUrls.add(urlStr)
                    val host = chain.request().url.host
                    if (failAllHosts || host == "host0.example.com" || host == "host1.example.com") {
                        throw ConnectException("Failed to connect to $urlStr")
                    }
                    val action = chain.request().url.queryParameter("action").orEmpty()
                    val bodyText = when {
                        urlStr.contains("/xmltv.php") -> """
                            <tv>
                              <channel id="espn.us"><display-name>ESPN</display-name></channel>
                              <programme start="$epgStartStr" stop="$epgStopStr" channel="espn.us">
                                <title>SportsCenter</title>
                              </programme>
                            </tv>
                        """.trimIndent()
                        action == "get_live_categories" -> """[{"category_id":"10","category_name":"US Sports"}]"""
                        action == "get_live_streams" -> """[{"stream_id":101,"name":"ESPN HD","epg_channel_id":"espn.us","category_id":"10","tv_archive":0}]"""
                        action == "get_vod_categories" -> """[{"category_id":"20","category_name":"Action"}]"""
                        else -> """{"user_info":{"auth":1,"status":"Active","max_connections":"2","allowed_output_formats":["ts"]},"server_info":{"timezone":"UTC"}}"""
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bodyText.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val http = IptvHttpClient(okClient)
            val repo = SyncRepository(db = db, secretProvider = secrets, httpClient = http)
            val err = repo.syncSingleSource(src.id)
            assertNull(err, "Expected sync to recover via host2 fallback, got: $err")
            assertEquals(1, db.channelDao().countVisibleForSource(src.id))
            val xmltvHits = hitUrls.filter { "/xmltv.php" in it }
            assertEquals(1, xmltvHits.size)
            assertTrue(
                xmltvHits.first().startsWith("https://host2.example.com/"),
                "Expected EPG fetch to go directly to working host2: $xmltvHits",
            )

            // VOD repository also rotates past failed hosts 0 and 1 to host2
            val vodRepo = IptvVodRepository(httpClient = http)
            val vodCats = vodRepo.getCategoriesAsync(
                source = src,
                secrets = rawSecrets,
                kind = VodKind.MOVIE,
                globalDefaultUserAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                forceRefresh = true,
            )
            assertEquals(listOf("Action"), vodCats.map { it.name })

            // When all hosts fail, secrets (including fallback URL paths/credentials) remain redacted
            assertEquals(1, db.epgProgramDao().countForSource(src.id))
            val storedEpg = db.epgProgramDao().getAllProgramsInWindow(nowSec - 3600L, nowSec + 7200L)
            assertEquals(listOf("SportsCenter"), storedEpg.map { it.title })

            failAllHosts = true
            val allFailErr = repo.syncSingleSource(src.id)!!
            assertFalse(allFailErr.contains("u_secret"), "Username leaked in: $allFailErr")
            assertFalse(allFailErr.contains("p_secret"), "Password leaked in: $allFailErr")
        } finally {
            db.close()
            dir.deleteRecursively()
            Unit
        }
    }

    @Test
    fun customSeedImporterReplacesExistingSourcesAndRunsIdempotentlyOnRealDatabase(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-gogreen-seed-importer-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "seed.db"))
        try {
            val prefs = InMemoryPreferencesStore()
            val secretStore = InMemorySecretStore()
            val oldSrc = PlaylistSourceEntity(
                id = "src_old",
                name = "Legacy Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            db.playlistSourceDao().upsert(oldSrc)
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch_old_1",
                        sourceId = oldSrc.id,
                        streamRef = "https://legacy.example.com/1.ts",
                        title = "Old Channel",
                    ),
                ),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = oldSrc.id,
                        tvgIdLower = "old.1",
                        startEpochSec = 100L,
                        endEpochSec = 200L,
                        title = "Old Program",
                    ),
                ),
            )
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch_old_1", addedEpochSec = 50L))
            secretStore.setSecrets(oldSrc.id, SourceSecrets(playlistUrl = "https://legacy.example.com/playlist.m3u"))

            val rawSeedJson = """
                {
                  "seedId": "custom-seed-test-1",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_new_xc",
                      "name": "New XC",
                      "sourceType": "XTREAM",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "priority": 10,
                      "xtreamBaseUrl": "http://a.example.com",
                      "xtreamBackupBaseUrl": "http://b.example.com",
                      "xtreamFallbackBaseUrls": ["http://c.example.com", "http://b.example.com"],
                      "xtreamUsername": "u1",
                      "xtreamPassword": "p1"
                    },
                    {
                      "id": "src_new_m3u",
                      "name": "New M3U",
                      "sourceType": "M3U_PLAYLIST",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "priority": 20,
                      "playlistUrl": "https://cdn.example.com/list.m3u"
                    }
                  ]
                }
            """.trimIndent()

            var cacheClearedCount = 0
            val applied = CustomSeedImporter.applyJsonIfNeeded(
                rawJson = rawSeedJson,
                prefs = prefs,
                db = db,
                secretStore = secretStore,
                clearStartupCache = { cacheClearedCount++ },
            )
            assertTrue(applied)
            assertEquals(1, cacheClearedCount)
            assertTrue(prefs.getBoolean(CustomSeedImporter.PREF_ONBOARDING_COMPLETED, false))
            assertEquals("custom-seed-test-1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))

            val sourcesAfter = db.playlistSourceDao().getAll()
            assertEquals(listOf("src_new_xc", "src_new_m3u"), sourcesAfter.map { it.id })
            assertEquals(0, db.channelDao().countVisibleForSource(oldSrc.id))
            assertEquals(0, db.epgProgramDao().countForSource(oldSrc.id))
            assertNull(secretStore.allSecrets()[oldSrc.id])

            val storedNewSecrets = secretStore.getSecrets("src_new_xc")
            assertEquals("http://a.example.com", storedNewSecrets.xtreamBaseUrl)
            assertEquals("http://b.example.com", storedNewSecrets.xtreamBackupBaseUrl)
            assertEquals(listOf("http://c.example.com"), storedNewSecrets.xtreamFallbackBaseUrls)

            // Channels synced after seeding are preserved on subsequent launches with the same seedId
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch_new_1",
                        sourceId = "src_new_xc",
                        streamRef = "xtream:live:42.ts",
                        title = "Synced Channel",
                        visibility = "visible",
                    ),
                ),
            )
            val reapplied = CustomSeedImporter.applyJsonIfNeeded(
                rawJson = rawSeedJson,
                prefs = prefs,
                db = db,
                secretStore = secretStore,
                clearStartupCache = { cacheClearedCount++ },
            )
            assertFalse(reapplied)
            assertEquals(1, cacheClearedCount)
            assertEquals(1, db.channelDao().countVisibleForSource("src_new_xc"))
        } finally {
            db.close()
            dir.deleteRecursively()
            Unit
        }
    }
}

private class GoGreenFakeVodDownloadDao : VodDownloadDao {
    private val lock = Any()
    private val rows = LinkedHashMap<String, VodDownloadEntity>()

    override fun observeForProfile(profileId: String) =
        flowOf(synchronized(lock) { rows.values.filter { it.profileId == profileId } })
    override fun observeAll() = flowOf(synchronized(lock) { rows.values.toList() })
    override suspend fun getForProfile(profileId: String): List<VodDownloadEntity> =
        synchronized(lock) { rows.values.filter { it.profileId == profileId } }
    override suspend fun getAll(): List<VodDownloadEntity> =
        synchronized(lock) { rows.values.toList() }
    override suspend fun getById(downloadId: String): VodDownloadEntity? =
        synchronized(lock) { rows[downloadId] }
    override suspend fun findByItem(itemKind: String, itemId: String, profileId: String): VodDownloadEntity? =
        synchronized(lock) { rows.values.firstOrNull { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId } }
    override suspend fun findDownloadIdIgnoringCase(downloadId: String): VodDownloadEntity? =
        getAll().firstOrNull { it.downloadId.equals(downloadId, ignoreCase = true) }

    override suspend fun findAllByItem(itemKind: String, itemId: String, profileId: String): List<VodDownloadEntity> =
        synchronized(lock) { rows.values.filter { it.profileId == profileId && it.itemKind == itemKind && it.itemId == itemId } }
    override suspend fun upsert(entity: VodDownloadEntity) {
        synchronized(lock) { rows[entity.downloadId] = entity }
    }
    override suspend fun updateProgress(
        downloadId: String,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
        updatedAtEpochMs: Long,
    ) {
        synchronized(lock) {
            val cur = rows[downloadId] ?: return
            rows[downloadId] = cur.copy(
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                status = status,
                errorDetail = errorDetail,
                updatedAtEpochMs = updatedAtEpochMs,
            )
        }
    }
    override suspend fun deleteById(downloadId: String) {
        synchronized(lock) { rows.remove(downloadId) }
    }
    override suspend fun deleteForProfile(profileId: String) {
        synchronized(lock) { rows.entries.removeAll { it.value.profileId == profileId } }
    }
}
