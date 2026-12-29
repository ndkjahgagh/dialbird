package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.HttpRangeTransferEngine
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WaveP31B2RemediationTest {

    private val createdClients = mutableListOf<OkHttpClient>()

    @After
    fun tearDownClients() {
        createdClients.forEach { it.closeForTest() }
        createdClients.clear()
    }

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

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
        createdClients += ok
        return IptvHttpClient(baseClient = ok)
    }

    // ==================== M23: Free-space reserve & ENOSPC handling ====================

    @Test
    fun m23_preCheckRejectsInsufficientFreeSpaceAndEnospcPausesSafely() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m23_downloads".toPath().also { fs.createDirectories(it) }
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                fileSystem = fs,
                usableSpaceBytesProvider = { 100L * 1024L * 1024L }, // 100 MiB free
                freeSpaceReserveBytes = 512L * 1024L * 1024L, // 512 MiB reserve
                streamOpener = { url, _, _, _ ->
                    HttpBufferedResponse(
                        source = Buffer().write(ByteArray(1024) { 0x42 }),
                        code = 200,
                        finalUrl = url,
                        contentLength = 1024L,
                    )
                },
            )
            mgr.enqueue("dl_lowspace", sourceId = "iptv", itemKind = "iptv_movie", itemId = "m1", title = "BigFilm", streamRef = "https://cdn.example.com/big.mp4")
            val res = mgr.download("dl_lowspace", ResolvedPlaybackRequest("https://cdn.example.com/big.mp4", "UA"))
            assertEquals(VodDownloadEntity.STATUS_FAILED, res.status)
            assertEquals(VodDownloadManager.ERR_INSUFFICIENT_STORAGE, res.errorDetail)

            // Mid-stream ENOSPC IOException pauses with ERR_INSUFFICIENT_STORAGE without throwing
            val enospcMgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                fileSystem = fs,
                usableSpaceBytesProvider = { -1L },
                streamOpener = { url, _, _, _ ->
                    var reads = 0
                    val src = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (reads++ == 0) {
                                sink.write(ByteArray(128) { 0x55 })
                                return 128L
                            }
                            throw IOException("write failed: ENOSPC (No space left on device)")
                        }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                    HttpBufferedResponse(source = src, code = 200, finalUrl = url, contentLength = 10_000L)
                },
            )
            enospcMgr.enqueue("dl_enospc", sourceId = "iptv", itemKind = "iptv_movie", itemId = "m2", title = "EnospcFilm", streamRef = "https://cdn.example.com/e.mp4")
            val paused = enospcMgr.download("dl_enospc", ResolvedPlaybackRequest("https://cdn.example.com/e.mp4", "UA"))
            assertEquals(VodDownloadEntity.STATUS_PAUSED, paused.status)
            assertEquals(VodDownloadManager.ERR_INSUFFICIENT_STORAGE, paused.errorDetail)
            assertTrue(HttpRangeTransferEngine.isOutOfSpaceError(IOException("SQLITE_FULL: database or disk is full")))
        } finally {
            db.close()
        }
    }

    // ==================== M24: Non-media / HTML / JSON / HLS / empty 200 guard ====================

    @Test
    fun m24_rejectsHtmlJsonHlsAndEmptyResponsesAndPreservesPartOnResume() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m24_downloads".toPath().also { fs.createDirectories(it) }
            val payloads = listOf(
                "html" to ("<!DOCTYPE html><html><body>Account expired</body></html>".encodeToByteArray() to "text/html"),
                "json" to ("""{"error":"max connections"}""".encodeToByteArray() to "application/json"),
                "hls" to ("#EXTM3U\n#EXT-X-VERSION:3\nseg0.ts\n".encodeToByteArray() to "application/vnd.apple.mpegurl"),
                "html_mislabelled" to ("  <html><body>403</body></html>".encodeToByteArray() to "text/plain"),
                "empty" to (ByteArray(0) to "video/mp4"),
            )
            for ((idx, pair) in payloads.withIndex()) {
                val (label, bodyAndCt) = pair
                val (bytes, ct) = bodyAndCt
                val mgr = VodDownloadManager(
                    dao = db.vodDownloadDao(),
                    downloadsDir = dir,
                    fileSystem = fs,
                    streamOpener = { url, _, _, _ ->
                        HttpBufferedResponse(
                            source = Buffer().write(bytes),
                            code = 200,
                            finalUrl = url,
                            contentLength = bytes.size.toLong(),
                            contentType = ct,
                        )
                    },
                )
                val id = "dl_m24_$idx"
                val enq = mgr.enqueue(id, sourceId = "iptv", itemKind = "iptv_movie", itemId = id, title = "Bad_$label", streamRef = "https://cdn.example.com/$label.mp4")
                // Seed an existing .part to prove resume HTTP 200 non-media does NOT destroy it
                val partPath = mgr.partPathFor(enq.localPath.toPath())
                fs.write(partPath) { writeUtf8("EXISTING_GOOD_VIDEO_PROGRESS") }
                val res = mgr.download(id, ResolvedPlaybackRequest("https://cdn.example.com/$label.mp4", "UA"))
                assertEquals("Case $label must fail, not complete", VodDownloadEntity.STATUS_FAILED, res.status)
                assertTrue("Existing .part must be preserved on non-media 200 for $label", fs.exists(partPath))
                assertEquals("EXISTING_GOOD_VIDEO_PROGRESS", fs.read(partPath) { readUtf8() })
            }
        } finally {
            db.close()
        }
    }

    // ==================== M26: Re-enqueue reuses localPath & cleans up changed extension ====================

    @Test
    fun m26_reEnqueueReusesExistingPathOnRenameAndCleansOldPartOnExtChange() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m26_downloads".toPath().also { fs.createDirectories(it) }
            val mgr = VodDownloadManager(dao = db.vodDownloadDao(), downloadsDir = dir, fileSystem = fs)

            val first = mgr.enqueue(
                downloadId = "dl_m26",
                sourceId = "plex",
                itemKind = "plex_episode",
                itemId = "ep5",
                title = "Show S1E5 Episode 5",
                streamRef = "https://cdn.example.com/ep5.mkv",
                containerExt = "mkv",
            )
            val part1 = mgr.partPathFor(first.localPath.toPath())
            fs.write(part1) { write(ByteArray(4096) { 0x33 }) }
            db.vodDownloadDao().updateProgress("dl_m26", 4096L, 10_000L, VodDownloadEntity.STATUS_PAUSED, "", 1L)

            // Re-enqueue after Plex renames episode title -> must reuse localPath and keep .part
            val renamed = mgr.enqueue(
                downloadId = "dl_m26",
                sourceId = "plex",
                itemKind = "plex_episode",
                itemId = "ep5",
                title = "Show S1E5 The Real Episode Title",
                streamRef = "https://cdn.example.com/ep5.mkv",
                containerExt = "mkv",
            )
            assertEquals(first.localPath, renamed.localPath)
            assertEquals(4096L, renamed.bytesDownloaded)
            assertTrue(fs.exists(part1))

            // Changing container extension cleans old .part and resets bytesDownloaded to measured 0
            val changedExt = mgr.enqueue(
                downloadId = "dl_m26",
                sourceId = "plex",
                itemKind = "plex_episode",
                itemId = "ep5",
                title = "Show S1E5 The Real Episode Title",
                streamRef = "https://cdn.example.com/ep5.mp4",
                containerExt = "mp4",
            )
            assertNotEquals(first.localPath, changedExt.localPath)
            assertFalse("Old .part must be deleted on container change", fs.exists(part1))
            assertEquals(0L, changedExt.bytesDownloaded)
        } finally {
            db.close()
        }
    }

    // ==================== M36: Concurrent PlexTranscodeDownloader quota coordination ====================

    @Test
    fun m36_concurrentTranscodesShareQuotaViaCoordinatorAndEnforceCap() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = SynchronizedFileSystem(FakeFileSystem())
            val dir = "/m36_downloads".toPath().also { fs.createDirectories(it) }
            val cfg = PlexConfig(
                accountToken = "tok123",
                serverAccessToken = "tok123",
                clientIdentifier = "cid",
                lanBaseUrls = listOf("http://192.168.1.20:32400"),
            )
            val seg1Entered = AtomicInteger(0)
            val bothAtSeg1 = CompletableDeferred<Unit>()
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                plexClient = PlexClient(mockHttpClient { 200 to "{}" }),
                fileSystem = fs,
                defaultMaxStorageBytes = 60L, // Two 20B seg0 writes fit (40B <= 60B); 25B seg1 exceeds 60B combined
                textFetcher = { url, _, _ ->
                    if ("start.m3u8" in url) {
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nindex.m3u8\n"
                    } else {
                        "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXTINF:4.0,\nseg1.ts\n#EXT-X-ENDLIST\n"
                    }
                },
                streamOpener = { url, _, _, _ ->
                    val isSeg0 = url.endsWith("seg0.ts")
                    val src = object : Source {
                        var done = false
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (done) return -1L
                            done = true
                            return if (isSeg0) {
                                sink.write(ByteArray(20) { 0x41 })
                                20L
                            } else {
                                if (seg1Entered.incrementAndGet() >= 2) {
                                    bothAtSeg1.complete(Unit)
                                }
                                runBlocking { withTimeout(5_000L) { bothAtSeg1.await() } }
                                sink.write(ByteArray(25) { 0x42 })
                                25L
                            }
                        }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                    HttpBufferedResponse(source = src, code = 200, finalUrl = url, contentLength = -1L)
                },
                maxSegmentRetries = 0,
                sleeper = {},
            )
            val item1 = PlexMediaItem(ratingKey = "101", key = "/library/metadata/101", type = "movie", title = "Movie 1")
            val item2 = PlexMediaItem(ratingKey = "102", key = "/library/metadata/102", type = "movie", title = "Movie 2")
            downloader.enqueue("tx_1", item = item1, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = "http://192.168.1.20:32400", token = "tok123")
            downloader.enqueue("tx_2", item = item2, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = "http://192.168.1.20:32400", token = "tok123")

            val j1 = async(Dispatchers.IO) {
                downloader.downloadTranscoded("tx_1", item1, PlexDownloadMode.TRANSCODED_720P_4M, cfg, "http://192.168.1.20:32400", PlexRouteTier.LAN_HTTP)
            }
            val j2 = async(Dispatchers.IO) {
                downloader.downloadTranscoded("tx_2", item2, PlexDownloadMode.TRANSCODED_720P_4M, cfg, "http://192.168.1.20:32400", PlexRouteTier.LAN_HTTP)
            }
            val (r1, r2) = awaitAll(j1, j2)
            assertTrue(
                "At least one concurrent transcode must hit quota: r1=${r1.status}/${r1.errorDetail}, r2=${r2.status}/${r2.errorDetail}",
                r1.errorDetail == VodDownloadManager.ERR_QUOTA_EXCEEDED || r2.errorDetail == VodDownloadManager.ERR_QUOTA_EXCEEDED,
            )
        } finally {
            db.close()
        }
    }

    // ==================== M38 & M73: Synced outbox rewatch, outbox pruning & user pause ====================

    @Test
    fun m38_m73_smartDownloadRewatchAndUserPauseBehavior() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m38_m73_downloads".toPath().also { fs.createDirectories(it) }
            val now = 1_800_000_000_000L
            // Seed a synced historical outbox row with markedWatched = true (e.g. watched months ago)
            // and an old synced row > 30 days old to verify flushPending prunes it.
            val outboxDao = db.plexOfflineProgressOutboxDao()
            outboxDao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "u1",
                    serverMachineId = "srv1",
                    ratingKey = "ep1",
                    positionMs = 1_800_000L,
                    durationMs = 1_800_000L,
                    markedWatched = true,
                    updatedAtEpochMs = now - 5_000L,
                    syncedAtEpochMs = now - 1_000L,
                ),
            )
            outboxDao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    plexUserUuid = "u1",
                    serverMachineId = "srv1",
                    ratingKey = "ep_ancient",
                    positionMs = 1_000L,
                    durationMs = 1_000L,
                    markedWatched = true,
                    updatedAtEpochMs = now - 40L * 86_400_000L,
                    syncedAtEpochMs = now - 40L * 86_400_000L,
                ),
            )

            // flushPending prunes synced rows older than 30 days
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "tok",
                serverAccessToken = "tok",
                clientIdentifier = "cid",
                serverMachineId = "srv1",
                lanBaseUrls = listOf("http://192.168.1.20:32400"),
            )
            PlexOfflineOutboxSyncer.flushPending(
                db = db,
                plexClient = PlexClient(),
                config = cfg,
                baseUrl = "http://192.168.1.20:32400",
                deviceName = "Test",
                nowEpochMs = { now },
            )
            assertEquals(null, outboxDao.getByKey(UserProfileEntity.DEFAULT_ID, "u1", "srv1", "ep_ancient"))
            assertTrue(outboxDao.getByKey(UserProfileEntity.DEFAULT_ID, "u1", "srv1", "ep1") != null)

            // Server now reports ep1 as unwatched (viewCount=0) and ep2 as unwatched (viewCount=0).
            val http = mockHttpClient { url ->
                when {
                    url.contains("/allLeaves") -> 200 to """{"MediaContainer":{"Metadata":[
                        {"ratingKey":"ep1","key":"/library/metadata/ep1","type":"episode","title":"Ep 1","grandparentRatingKey":"show1","grandparentTitle":"Show","parentIndex":1,"index":1,"viewCount":0,"Media":[{"Part":[{"key":"/library/parts/1/file.mkv","container":"mkv","size":20}]}]},
                        {"ratingKey":"ep2","key":"/library/metadata/ep2","type":"episode","title":"Ep 2","grandparentRatingKey":"show1","grandparentTitle":"Show","parentIndex":1,"index":2,"viewCount":0,"Media":[{"Part":[{"key":"/library/parts/2/file.mkv","container":"mkv","size":20}]}]}
                    ]}}"""
                    else -> 200 to """{"MediaContainer":{"Metadata":[]}}"""
                }
            }
            val downloadedIds = ArrayList<String>()
            val vodMgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                fileSystem = fs,
                streamOpener = { url, _, _, _ ->
                    downloadedIds += url
                    HttpBufferedResponse(
                        source = Buffer().write(ByteArray(20) { 0x44 }),
                        code = 200,
                        finalUrl = url,
                        contentLength = 20L,
                    )
                },
            )
            val smartMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = PlexClient(http),
                vodDownloadManager = vodMgr,
                downloadsDir = dir,
                fileSystem = fs,
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    seriesRatingKey = "show1",
                    seriesTitle = "Show",
                    serverMachineId = "srv1",
                    keepNextUnwatchedCount = 2,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = false,
                    enabled = true,
                ),
            )

            // Pre-pause ep2 with userInitiated = true (M73)
            val ep2Id = VodDownloadManager.buildScopedPlexDownloadId(
                profileId = UserProfileEntity.DEFAULT_ID,
                serverMachineId = "srv1",
                plexUserUuid = "u1",
                itemKind = "plex_episode",
                ratingKey = "ep2",
            )
            vodMgr.enqueue(ep2Id, sourceId = "plex", itemKind = "plex_episode", itemId = "ep2", seriesId = "show1", title = "Ep 2", streamRef = "http://192.168.1.20:32400/library/parts/2/file.mkv", plexServerMachineId = "srv1", plexUserUuid = "u1")
            vodMgr.pause(ep2Id, userInitiated = true)
            assertEquals(VodDownloadManager.ERR_USER_PAUSED, db.vodDownloadDao().getById(ep2Id)?.errorDetail)

            // Evaluate smart rules:
            // - ep1 MUST be downloaded despite historical synced outbox markedWatched=true (M38)
            // - ep2 MUST be skipped because it is user-paused (M73)
            smartMgr.evaluateAndSync(
                config = cfg,
                baseUrl = "http://192.168.1.20:32400",
                routeTier = PlexRouteTier.LAN_HTTP,
                profileTokenResolver = { _, _ -> "tok" to "u1" },
            )
            val ep1Id = VodDownloadManager.buildScopedPlexDownloadId(
                profileId = UserProfileEntity.DEFAULT_ID,
                serverMachineId = "srv1",
                plexUserUuid = "u1",
                itemKind = "plex_episode",
                ratingKey = "ep1",
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, db.vodDownloadDao().getById(ep1Id)?.status)
            assertEquals(VodDownloadEntity.STATUS_PAUSED, db.vodDownloadDao().getById(ep2Id)?.status)

            // Second evaluation MUST NOT prune ep1 (serverAuthoritative = true prevents download-then-delete loop)
            val second = smartMgr.evaluateAndSync(
                config = cfg,
                baseUrl = "http://192.168.1.20:32400",
                routeTier = PlexRouteTier.LAN_HTTP,
                profileTokenResolver = { _, _ -> "tok" to "u1" },
            )
            assertEquals(0, second.prunedCount)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, db.vodDownloadDao().getById(ep1Id)?.status)
        } finally {
            db.close()
        }
    }

    // ==================== M76: Live storage cap provider ====================

    @Test
    fun m76_liveMaxStorageBytesProviderAppliesImmediatelyOnResumeWithoutRecreatingManager() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m76_downloads".toPath().also { fs.createDirectories(it) }
            val liveCap = AtomicLong(10L) // initially too small for 100-byte video
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                fileSystem = fs,
                maxStorageBytesProvider = { liveCap.get() },
                streamOpener = { url, _, _, _ ->
                    HttpBufferedResponse(
                        source = Buffer().write(ByteArray(100) { 0x4A }),
                        code = 200,
                        finalUrl = url,
                        contentLength = 100L,
                    )
                },
            )
            mgr.enqueue("dl_m76", sourceId = "iptv", itemKind = "iptv_movie", itemId = "m76", title = "CapFilm", streamRef = "https://cdn.example.com/cap.mp4")
            val first = mgr.download("dl_m76", ResolvedPlaybackRequest("https://cdn.example.com/cap.mp4", "UA"))
            assertEquals(VodDownloadEntity.STATUS_FAILED, first.status)
            assertEquals(VodDownloadManager.ERR_QUOTA_EXCEEDED, first.errorDetail)

            // Raise cap dynamically; resume() on the SAME cached manager must succeed immediately
            liveCap.set(10_000L)
            val resumed = mgr.resume("dl_m76", ResolvedPlaybackRequest("https://cdn.example.com/cap.mp4", "UA"))
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, resumed.status)
        } finally {
            db.close()
        }
    }

    // ==================== M91: Rebase Plex subtitle sidecars onto active route ====================

    @Test
    fun m91_rebaseSubtitleSidecarsRebuildsAndRebasesUrlsOntoActiveRoute() {
        val cfg = PlexConfig(
            accountToken = "tok",
            clientIdentifier = "cid",
            lanBaseUrls = listOf("http://192.168.1.20:32400"),
            wanBaseUrls = listOf("https://plex.example.com:32400"),
        )
        val oldSidecars = Json.encodeToString(
            listOf(
                PlexExternalSubtitle(
                    streamId = 7L,
                    language = "English",
                    languageCode = "eng",
                    displayTitle = "English",
                    codec = "srt",
                    url = "http://192.168.1.20:32400/library/streams/7.srt",
                ),
            ),
        )
        val entry = VodDownloadEntity(
            downloadId = "tx_m91",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "500",
            title = "Film",
            streamRef = "",
            localPath = "/dl/Film_tx_m91.ts",
            status = VodDownloadEntity.STATUS_PAUSED,
            subtitleSidecarsJson = oldSidecars,
        )

        // 1) Fallback item without primaryPart rebases LAN origin -> WAN origin
        val fallbackItem = PlexMediaItem(ratingKey = "500", key = "/library/metadata/500", type = "movie", title = "Film")
        val rebasedFallback = PlexTranscodeDownloader.rebaseSubtitleSidecarsForRoute(
            entry = entry,
            item = fallbackItem,
            config = cfg,
            cleanBase = "https://plex.example.com:32400",
        )
        assertTrue(rebasedFallback.contains("https://plex.example.com:32400/library/streams/7.srt"))

        // 2) Full item with primaryPart streams rebuilds directly on WAN origin
        val fullItem = fallbackItem.copy(
            media = listOf(
                PlexMediaVersion(
                    parts = listOf(
                        PlexMediaPart(
                            id = 1L,
                            key = "/library/parts/1/file.mkv",
                            streams = listOf(
                                PlexMediaStream(id = 7L, streamType = 3, codec = "srt", language = "English", languageCode = "eng", key = "/library/streams/7"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val rebuilt = PlexTranscodeDownloader.rebaseSubtitleSidecarsForRoute(
            entry = entry.copy(subtitleSidecarsJson = "[]"),
            item = fullItem,
            config = cfg,
            cleanBase = "https://plex.example.com:32400",
        )
        assertTrue(rebuilt.contains("https://plex.example.com:32400/library/streams/7"))
    }

    // ==================== M154: Reconcile stale DOWNLOADING/QUEUED rows ====================

    @Test
    fun m154_reconcileInterruptedDownloadsResetsStaleRowsToPausedWithPartSize() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m154_downloads".toPath().also { fs.createDirectories(it) }
            val mgr = VodDownloadManager(dao = db.vodDownloadDao(), downloadsDir = dir, fileSystem = fs)
            val tx = PlexTranscodeDownloader(dao = db.vodDownloadDao(), downloadsDir = dir, plexClient = PlexClient(), fileSystem = fs)

            val target1 = mgr.resolveSafeTargetPath("stale_1", "StaleMovie", "mp4")
            fs.write(mgr.partPathFor(target1)) { write(ByteArray(2048) { 0x11 }) }
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "stale_1",
                    sourceId = "iptv",
                    itemKind = "iptv_movie",
                    itemId = "m1",
                    title = "StaleMovie",
                    streamRef = "https://cdn.example.com/1.mp4",
                    localPath = target1.toString(),
                    bytesDownloaded = 9999L,
                    totalBytes = 50_000L,
                    status = VodDownloadEntity.STATUS_DOWNLOADING,
                ),
            )
            val target2 = tx.resolveSafeTargetPath("stale_tx", "StaleTx", "ts")
            fs.write("${target2}.part".toPath()) { write(ByteArray(1024) { 0x22 }) }
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = "stale_tx",
                    sourceId = "plex",
                    itemKind = "plex_movie",
                    itemId = "p1",
                    title = "StaleTx",
                    streamRef = "",
                    localPath = target2.toString(),
                    bytesDownloaded = 0L,
                    totalBytes = 20_000L,
                    status = VodDownloadEntity.STATUS_QUEUED,
                    downloadMode = PlexDownloadMode.TRANSCODED_720P_4M.name,
                ),
            )

            assertEquals(1, mgr.reconcileInterruptedDownloads())
            assertEquals(1, tx.reconcileInterruptedDownloads())

            val r1 = db.vodDownloadDao().getById("stale_1")!!
            assertEquals(VodDownloadEntity.STATUS_PAUSED, r1.status)
            assertEquals(2048L, r1.bytesDownloaded)
            assertEquals("", r1.errorDetail)

            val r2 = db.vodDownloadDao().getById("stale_tx")!!
            assertEquals(VodDownloadEntity.STATUS_PAUSED, r2.status)
            assertEquals(1024L, r2.bytesDownloaded)
            assertEquals("", r2.errorDetail)
        } finally {
            db.close()
        }
    }

    // ==================== M187: Per-segment bounded retry in PlexTranscodeDownloader ====================

    @Test
    fun m187_transcodeSegmentRetriesTransientIoAfterTruncatingPartialSegment() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/m187_downloads".toPath().also { fs.createDirectories(it) }
            val cfg = PlexConfig(
                accountToken = "tok123",
                serverAccessToken = "tok123",
                clientIdentifier = "cid",
                lanBaseUrls = listOf("http://192.168.1.20:32400"),
            )
            val seg1Attempts = AtomicInteger(0)
            val sleeps = ArrayList<Long>()
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                plexClient = PlexClient(mockHttpClient { 200 to "{}" }),
                fileSystem = fs,
                textFetcher = { url, _, _ ->
                    if ("start.m3u8" in url) {
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nindex.m3u8\n"
                    } else {
                        "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXTINF:4.0,\nseg1.ts\n#EXT-X-ENDLIST\n"
                    }
                },
                streamOpener = { url, _, _, _ ->
                    if (url.endsWith("seg0.ts")) {
                        HttpBufferedResponse(source = Buffer().writeUtf8("SEG0_OK_"), code = 200, finalUrl = url, contentLength = 8L)
                    } else {
                        val attempt = seg1Attempts.incrementAndGet()
                        if (attempt == 1) {
                            // Emit partial garbage then fail mid-body -> must be truncated before retry!
                            var step = 0
                            val flaky = object : Source {
                                override fun read(sink: Buffer, byteCount: Long): Long {
                                    if (step++ == 0) {
                                        sink.writeUtf8("CORRUPT")
                                        return 7L
                                    }
                                    throw IOException("Connection reset by peer")
                                }
                                override fun timeout(): Timeout = Timeout.NONE
                                override fun close() = Unit
                            }.buffer()
                            HttpBufferedResponse(source = flaky, code = 200, finalUrl = url, contentLength = -1L)
                        } else {
                            HttpBufferedResponse(source = Buffer().writeUtf8("SEG1_OK!"), code = 200, finalUrl = url, contentLength = 8L)
                        }
                    }
                },
                maxSegmentRetries = 2,
                sleeper = { sleeps += it },
            )
            val item = PlexMediaItem(ratingKey = "777", key = "/library/metadata/777", type = "movie", title = "RetryMovie")
            downloader.enqueue("tx_m187", item = item, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = "http://192.168.1.20:32400", token = "tok123")
            val done = downloader.downloadTranscoded("tx_m187", item, PlexDownloadMode.TRANSCODED_720P_4M, cfg, "http://192.168.1.20:32400", PlexRouteTier.LAN_HTTP)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(2, seg1Attempts.get())
            assertEquals(listOf(500L), sleeps)
            assertEquals("SEG0_OK_SEG1_OK!", fs.read(done.localPath.toPath()) { readUtf8() })
        } finally {
            db.close()
        }
    }

    // ==================== P21: Hot transfer loop does not poll isWifiConnected per 8 KiB read ====================

    @Test
    fun p21_wifiOnlyTransferDoesNotCallIsWifiConnectedOnEvery8KiBRead() = runBlocking {
        val db = newInMemoryDb()
        try {
            val fs = FakeFileSystem()
            val dir = "/p21_downloads".toPath().also { fs.createDirectories(it) }
            val wifiCalls = AtomicInteger(0)
            val totalChunks = 64 // 64 x 8 KiB = 512 KiB
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir,
                fileSystem = fs,
                isWifiConnected = {
                    wifiCalls.incrementAndGet()
                    true
                },
                streamOpener = { url, _, _, _ ->
                    var emitted = 0
                    val src = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (emitted++ >= totalChunks) return -1L
                            sink.write(ByteArray(8192) { 0x5A })
                            return 8192L
                        }
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                    HttpBufferedResponse(source = src, code = 200, finalUrl = url, contentLength = totalChunks * 8192L)
                },
            )
            mgr.enqueue("dl_p21", sourceId = "iptv", itemKind = "iptv_movie", itemId = "p21", title = "FastWifi", streamRef = "https://cdn.example.com/fast.mp4")
            val done = mgr.download("dl_p21", ResolvedPlaybackRequest("https://cdn.example.com/fast.mp4", "UA"), wifiOnly = true)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertTrue("Expected far fewer Wi-Fi checks than 64 reads, got ${wifiCalls.get()}", wifiCalls.get() <= 6)
        } finally {
            db.close()
        }
    }
}
