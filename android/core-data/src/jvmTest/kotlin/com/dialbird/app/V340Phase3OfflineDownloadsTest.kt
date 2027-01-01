package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V340Phase3OfflineDownloadsTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @After
    fun cleanup() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun createTempDb(): Pair<DialbirdDatabase, File> {
        val dir = Files.createTempDirectory("dialbird-v340-phase3").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        return db to dir
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = when {
            hostname.startsWith("192-168-0-50.") -> listOf(InetAddress.getByName("192.168.0.50"))
            else -> listOf(InetAddress.getByName("203.0.113.20"))
        }
    }

    @Test
    fun plexOriginalRangeDownloadRewritesSubtitleSidecarsAndPreservesMarkers() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val fullVideo = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".encodeToByteArray()
        val smiAsSrtPayload = "1\n00:00:01,000 --> 00:00:03,000\nHello Offline\n"
        val assPayload = "[Script Info]\nTitle: Test ASS\n"
        val posterPayload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

        val recordedRequests = CopyOnWriteArrayList<Pair<String, String?>>()
        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val range = req.header("Range")
                recordedRequests.add(url to range)
                when {
                    "/library/parts/88/file.mkv" in url -> {
                        val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                        if (start > 0) {
                            val slice = fullVideo.copyOfRange(start, fullVideo.size)
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(206)
                                .message("Partial Content")
                                .header("Content-Length", slice.size.toString())
                                .header("Content-Range", "bytes $start-${fullVideo.size - 1}/${fullVideo.size}")
                                .header("ETag", "\"plex-part-88\"")
                                .body(slice.toResponseBody("video/x-matroska".toMediaType()))
                                .build()
                        } else {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Length", fullVideo.size.toString())
                                .header("ETag", "\"plex-part-88\"")
                                .body(fullVideo.toResponseBody("video/x-matroska".toMediaType()))
                                .build()
                        }
                    }
                    "/library/streams/101" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(smiAsSrtPayload.toResponseBody("text/plain".toMediaType()))
                        .build()
                    "/library/streams/102" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(assPayload.toResponseBody("text/plain".toMediaType()))
                        .build()
                    "/photo/:/transcode" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(posterPayload.toResponseBody("image/jpeg".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        try {
            val mgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(okClient),
            )
            val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
            val token = "tok-orig-1"
            val item = PlexMediaItem(
                ratingKey = "701",
                key = "/library/metadata/701",
                type = "movie",
                title = "Dune Part Two",
                librarySectionTitle = "Movies",
                thumb = "/library/metadata/701/thumb/123",
                markers = listOf(
                    PlexMarker(id = 1L, type = "intro", startTimeOffsetMs = 10_000L, endTimeOffsetMs = 45_000L),
                    PlexMarker(id = 2L, type = "credits", startTimeOffsetMs = 9_000_000L, endTimeOffsetMs = 9_300_000L, final = true),
                ),
                media = listOf(
                    PlexMediaVersion(
                        container = "mkv",
                        parts = listOf(
                            PlexMediaPart(
                                id = 88L,
                                key = "/library/parts/88/file.mkv",
                                container = "mkv",
                                sizeBytes = fullVideo.size.toLong(),
                                streams = listOf(
                                    PlexMediaStream(id = 101L, streamType = 3, codec = "smi", languageCode = "eng", key = "/library/streams/101"),
                                    PlexMediaStream(id = 102L, streamType = 3, codec = "ass", languageCode = "jpn", key = "/library/streams/102"),
                                ),
                            ),
                        ),
                    ),
                ),
            )

            val enqueued = mgr.enqueuePlexOriginal(
                downloadId = "plex_701",
                profileId = "default",
                item = item,
                baseUrl = baseUrl,
                token = token,
                plexServerMachineId = "mach-1",
                plexUserUuid = "u-1",
            )
            assertEquals(PlexDownloadMode.ORIGINAL.name, enqueued.downloadMode)
            assertTrue("download=1" in enqueued.streamRef)

            // Pre-seed .part file and matching .ckpt validator with first 10 bytes to verify strict HTTP 206 Range resume
            val targetPath = enqueued.localPath.toPath()
            val partFile = File(mgr.partPathFor(targetPath).toString())
            partFile.writeBytes(fullVideo.copyOfRange(0, 10))
            VodDownloadManager.writeDownloadCheckpoint(
                fileSystem = okio.FileSystem.SYSTEM,
                ckptPath = mgr.checkpointPathFor(targetPath),
                checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(
                    etag = "\"plex-part-88\"",
                    totalBytes = fullVideo.size.toLong(),
                ),
            )

            val done = mgr.download(
                downloadId = enqueued.downloadId,
                request = ResolvedPlaybackRequest(
                    url = enqueued.streamRef,
                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                    headers = mapOf("X-Plex-Token" to token),
                ),
                posterDownloadUrl = PlexClient.buildImageUrl(baseUrl, item.thumb, token),
            )

            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(fullVideo.size.toLong(), done.bytesDownloaded)
            assertFalse(partFile.exists())
            assertEquals(fullVideo.decodeToString(), File(done.localPath).readBytes().decodeToString())

            // Verify validated Range resume completed in a single 206 request without byte-0 restart
            val partRequests = recordedRequests.filter { "/library/parts/88/file.mkv" in it.first }
            assertEquals(1, partRequests.size)
            assertEquals("bytes=10-", partRequests.single().second)

            // Verify .smi requested encoding=utf-8 & format=srt
            val smiReqUrl = recordedRequests.first { "/library/streams/101" in it.first }.first
            assertTrue("encoding=utf-8" in smiReqUrl)
            assertTrue("format=srt" in smiReqUrl)

            // Verify subtitleSidecarsJson rewritten with local sibling paths inside downloadsDir (no http URLs)
            val savedSidecars = json.decodeFromString<List<PlexExternalSubtitle>>(done.subtitleSidecarsJson)
            assertEquals(2, savedSidecars.size)
            for (sub in savedSidecars) {
                assertFalse(sub.url.startsWith("http"))
                val f = File(sub.url)
                assertTrue(f.exists())
                assertEquals(downloadsDir.canonicalPath, f.parentFile.canonicalPath)
            }
            assertEquals(smiAsSrtPayload, File(savedSidecars[0].url).readText())
            assertEquals(assPayload, File(savedSidecars[1].url).readText())

            // Verify markersJson preserved & poster downloaded locally without token leak
            val savedMarkers = OfflineDownloadMetadataCodec.decodeMarkers(done.markersJson)
            assertEquals(2, savedMarkers.size)
            assertEquals("intro", savedMarkers[0].type)
            assertEquals("credits", savedMarkers[1].type)
            assertFalse(done.posterUrl.startsWith("http"))
            assertTrue(File(done.posterUrl).exists())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun plexTranscodeDownloaderCheckpointsSegmentsResumesAndAlwaysStopsQsvSession() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val initBytes = "INIT_MP4_BOX_".encodeToByteArray()
        val seg0Bytes = "SEG0_QSV_DATA_".encodeToByteArray()
        val seg1Bytes = "SEG1_QSV_DATA_".encodeToByteArray()
        val seg2Bytes = "SEG2_QSV_DATA_".encodeToByteArray()
        val subBytes = "1\n00:00:00,000 --> 00:00:02,000\nTranscoded Sub\n"

        val requestedUrls = CopyOnWriteArrayList<String>()
        val stopCalls = CopyOnWriteArrayList<String>()
        val failOnSegment1 = AtomicInteger(1)

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                requestedUrls.add(url)
                when {
                    "/video/:/transcode/universal/start.m3u8" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080
                            session/sess-qsv-1/base/index.m3u8
                            """.trimIndent().toResponseBody("application/vnd.apple.mpegurl".toMediaType()),
                        )
                        .build()
                    "/session/sess-qsv-1/base/index.m3u8" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """
                            #EXTM3U
                            #EXT-X-VERSION:7
                            #EXT-X-MAP:URI="init-0.mp4"
                            #EXTINF:4.0,
                            00000.m4s
                            #EXTINF:4.0,
                            00001.m4s
                            #EXTINF:4.0,
                            00002.m4s
                            #EXT-X-ENDLIST
                            """.trimIndent().toResponseBody("application/vnd.apple.mpegurl".toMediaType()),
                        )
                        .build()
                    "/session/sess-qsv-1/base/init-0.mp4" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(initBytes.toResponseBody("video/mp4".toMediaType()))
                        .build()
                    "/session/sess-qsv-1/base/00000.m4s" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(seg0Bytes.toResponseBody("video/iso.segment".toMediaType()))
                        .build()
                    "/session/sess-qsv-1/base/00001.m4s" in url -> {
                        if (failOnSegment1.getAndDecrement() > 0) {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(503)
                                .message("Temporary QSV Busy")
                                .body(ByteArray(0).toResponseBody(null))
                                .build()
                        } else {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(seg1Bytes.toResponseBody("video/iso.segment".toMediaType()))
                                .build()
                        }
                    }
                    "/session/sess-qsv-1/base/00002.m4s" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(seg2Bytes.toResponseBody("video/iso.segment".toMediaType()))
                        .build()
                    "/library/streams/55" in url -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(subBytes.toResponseBody("text/plain".toMediaType()))
                        .build()
                    "/video/:/transcode/universal/stop" in url -> {
                        stopCalls.add(url)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("{}".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        try {
            val plexClient = PlexClient(IptvHttpClient(okClient))
            val downloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                maxSegmentRetries = 0,
            )
            val baseUrl = "https://192-168-0-50.abc.plex.direct:32400"
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "tok-qsv",
                clientIdentifier = "client-1",
                serverMachineId = "mach-1",
                lanBaseUrls = listOf(baseUrl),
            )
            val item = PlexMediaItem(
                ratingKey = "808",
                key = "/library/metadata/808",
                type = "episode",
                title = "Halfway",
                grandparentTitle = "Silo",
                grandparentRatingKey = "800",
                parentIndex = 1,
                index = 3,
                markers = listOf(PlexMarker(id = 7L, type = "intro", startTimeOffsetMs = 5_000L, endTimeOffsetMs = 35_000L)),
                media = listOf(
                    PlexMediaVersion(
                        container = "mkv",
                        parts = listOf(
                            PlexMediaPart(
                                id = 99L,
                                key = "/library/parts/99/file.mkv",
                                container = "mkv",
                                streams = listOf(
                                    PlexMediaStream(id = 55L, streamType = 3, codec = "srt", languageCode = "eng", key = "/library/streams/55"),
                                ),
                            ),
                        ),
                    ),
                ),
            )

            val enqueued = downloader.enqueue(
                downloadId = "qsv_808",
                item = item,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                baseUrl = baseUrl,
                token = "tok-qsv",
                plexServerMachineId = "mach-1",
            )

            // Attempt 1: fails on segment 1 -> stopTranscodeSession is called and partial/checkpoint files are
            // discarded so a stopped server session is never spliced into a fresh one on retry.
            val attempt1 = downloader.downloadTranscoded(
                downloadId = enqueued.downloadId,
                item = item,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.LAN_HTTP,
                sessionIdentifier = "sess-qsv-1",
            )
            assertEquals(VodDownloadEntity.STATUS_FAILED, attempt1.status)
            assertEquals(1, stopCalls.size)
            assertTrue("session=sess-qsv-1" in stopCalls[0])

            val startUrl = requestedUrls.first { "/video/:/transcode/universal/start.m3u8" in it }
            assertTrue("subtitles=none" in startUrl)
            assertTrue("autoAdjustQuality=0" in startUrl)
            assertTrue("location=lan" in startUrl)
            assertTrue("maxVideoBitrate=8000" in startUrl)
            assertTrue("videoResolution=1920x1080" in startUrl)

            val ckptFile = File("${enqueued.localPath}.ckpt")
            assertFalse(ckptFile.exists())
            assertFalse(File("${enqueued.localPath}.part").exists())

            // A stopped server session cannot safely be spliced into a new one.
            requestedUrls.clear()
            val attempt2 = downloader.downloadTranscoded(
                downloadId = enqueued.downloadId,
                item = item,
                mode = PlexDownloadMode.TRANSCODED_1080P_8M,
                config = cfg,
                baseUrl = baseUrl,
                routeTier = PlexRouteTier.LAN_HTTP,
                sessionIdentifier = "sess-qsv-1",
            )
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, attempt2.status)
            assertFalse(ckptFile.exists())
            assertFalse(File("${enqueued.localPath}.part").exists())
            assertTrue(requestedUrls.any { "init-0.mp4" in it })
            assertTrue(requestedUrls.any { "00000.m4s" in it })
            assertTrue(requestedUrls.any { "00001.m4s" in it })
            assertTrue(requestedUrls.any { "00002.m4s" in it })
            assertEquals(2, stopCalls.size)

            val expectedAll = initBytes + seg0Bytes + seg1Bytes + seg2Bytes
            assertEquals(expectedAll.decodeToString(), File(attempt2.localPath).readBytes().decodeToString())

            val localSidecars = json.decodeFromString<List<PlexExternalSubtitle>>(attempt2.subtitleSidecarsJson)
            assertEquals(1, localSidecars.size)
            assertFalse(localSidecars[0].url.startsWith("http"))
            assertEquals(subBytes, File(localSidecars[0].url).readText())

            // Verify external coroutine cancellation STILL guarantees stopTranscodeSession teardown
            val fetchStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val holdFetch = kotlinx.coroutines.CompletableDeferred<Unit>()
            val slowDownloader = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsDir.absolutePath.toPath(),
                plexClient = plexClient,
                textFetcher = { _, _, _ ->
                    fetchStarted.complete(Unit)
                    holdFetch.await()
                    ""
                },
            )
            slowDownloader.enqueue(
                downloadId = "qsv_cancel",
                item = item.copy(ratingKey = "809"),
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                baseUrl = baseUrl,
                token = "tok-qsv",
            )
            val cancelJob = launch {
                slowDownloader.downloadTranscoded(
                    downloadId = "qsv_cancel",
                    item = item.copy(ratingKey = "809"),
                    mode = PlexDownloadMode.TRANSCODED_720P_4M,
                    config = cfg,
                    baseUrl = baseUrl,
                    routeTier = PlexRouteTier.LAN_HTTP,
                    sessionIdentifier = "sess-cancel-9",
                )
            }
            fetchStarted.await()
            cancelJob.cancel()
            cancelJob.join()
            assertTrue(stopCalls.any { "session=sess-cancel-9" in it })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun plexSmartDownloadManagerEnforcesWifiQuotaKeepNextNAndOutboxGatedPrune() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val epPayload = "EPISODE_DATA_200_BYTES_".padEnd(200, 'X').encodeToByteArray()

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val body = when {
                    "/library/metadata/500/children" in url ->
                        """{"MediaContainer":{"Metadata":[
                            {"ratingKey":"501","key":"/library/metadata/501/children","type":"season","title":"Season 1","index":1}
                        ]}}"""
                    "/library/metadata/501/children" in url ->
                        """{"MediaContainer":{"Metadata":[
                            {"ratingKey":"510","key":"/library/metadata/510","type":"episode","title":"Watched Ep","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":1,"viewCount":1,"Media":[{"container":"mp4","Part":[{"id":1,"key":"/library/parts/1/file.mp4","container":"mp4","size":200}]}]},
                            {"ratingKey":"511","key":"/library/metadata/511","type":"episode","title":"Unwatched Ep 2","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":2,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":2,"key":"/library/parts/2/file.mp4","container":"mp4","size":200}]}]},
                            {"ratingKey":"512","key":"/library/metadata/512","type":"episode","title":"Unwatched Ep 3","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":3,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":3,"key":"/library/parts/3/file.mp4","container":"mp4","size":200}]}]},
                            {"ratingKey":"513","key":"/library/metadata/513","type":"episode","title":"Unwatched Ep 4","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":4,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":4,"key":"/library/parts/4/file.mp4","container":"mp4","size":200}]}]}
                        ]}}"""
                    "/library/parts/" in url -> {
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Length", epPayload.size.toString())
                            .body(epPayload.toResponseBody("video/mp4".toMediaType()))
                            .build()
                    }
                    else -> """{"MediaContainer":{}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        try {
            val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "tok-smart",
                clientIdentifier = "client-smart",
                serverMachineId = "mach-smart",
                wanBaseUrls = listOf(baseUrl),
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "mach-smart",
                    seriesRatingKey = "500",
                    seriesTitle = "Show",
                    keepNextUnwatchedCount = 2,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = true,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )

            val plexClient = PlexClient(IptvHttpClient(okClient))

            // 1. Wi-Fi-only guard: cellular/offline Wi-Fi skips downloading
            var wifiAvailable = false
            val wifiGuardedMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { wifiAvailable },
                maxStorageBytes = 350L, // fits 1 episode (200B), refuses 2nd (400B > 350B)
            )
            val cellularRes = wifiGuardedMgr.evaluateAndSync(cfg, baseUrl, PlexRouteTier.WAN)
            assertEquals(1, cellularRes.skippedWifi)
            assertEquals(0, cellularRes.enqueuedCount)
            assertTrue(db.vodDownloadDao().getAll().isEmpty())

            // 2. Wi-Fi enabled + tight storage quota (350B): downloads Ep 2 (200B), stops before Ep 3 (400B > 350B)
            wifiAvailable = true
            val quotaRes = wifiGuardedMgr.evaluateAndSync(cfg, baseUrl, PlexRouteTier.WAN)
            assertEquals(1, quotaRes.enqueuedCount)
            assertEquals(1, quotaRes.skippedQuota)
            assertNotNull(db.vodDownloadDao().findAllByItem("plex_episode", "511", "default").firstOrNull())
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "512", "default").firstOrNull())

            // 3. Generous quota: Keep Next 2 Unwatched downloads Ep 3 too, skips watched Ep 1 (510) and Ep 4 (513)
            val fullMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = plexClient,
                downloadsDir = downloadsDir.absolutePath.toPath(),
                isWifiConnected = { true },
                maxStorageBytes = 10_000L,
            )
            val fullRes = fullMgr.evaluateAndSync(cfg, baseUrl, PlexRouteTier.WAN)
            assertEquals(1, fullRes.enqueuedCount)
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "510", "default").firstOrNull())
            val ep2 = db.vodDownloadDao().findAllByItem("plex_episode", "511", "default").firstOrNull()
            val ep3 = db.vodDownloadDao().findAllByItem("plex_episode", "512", "default").firstOrNull()
            assertNotNull(ep2)
            assertNotNull(ep3)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, ep2.status)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, ep3.status)
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "513", "default").firstOrNull())

            // 4. Outbox-confirmed auto-prune:
            // Ep 2 watched offline with PENDING outbox row -> MUST NOT delete!
            db.plexOfflineProgressOutboxDao().upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "default",
                    plexUserUuid = "u-admin",
                    serverMachineId = "mach-smart",
                    ratingKey = "511",
                    positionMs = 1_900_000L,
                    durationMs = 2_000_000L,
                    markedWatched = true,
                    updatedAtEpochMs = 1_000L,
                    syncedAtEpochMs = null,
                ),
            )
            assertEquals(0, fullMgr.pruneWatchedAndSynced(profileId = "default", watchedRatingKeys = setOf("511")))
            assertTrue(File(ep2.localPath).exists())
            assertNotNull(db.vodDownloadDao().getById(ep2.downloadId))

            // Mark outbox row synced -> auto-prune deletes Ep 2 file and DB row cleanly, leaves Ep 3!
            db.plexOfflineProgressOutboxDao().markSyncedIfRevisionMatches(
                profileId = "default",
                plexUserUuid = "u-admin",
                serverMachineId = "mach-smart",
                ratingKey = "511",
                expectedUpdatedAtEpochMs = 1_000L,
                expectedQueueRevision = 0L,
                syncedAtEpochMs = 2_000L,
            )
            assertEquals(1, fullMgr.pruneWatchedAndSynced(profileId = "default", watchedRatingKeys = setOf("511")))
            assertFalse(File(ep2.localPath).exists())
            assertNull(db.vodDownloadDao().getById(ep2.downloadId))
            assertTrue(File(ep3.localPath).exists())
            assertNotNull(db.vodDownloadDao().getById(ep3.downloadId))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun plexSmartDownloadProtectsCrossServerMoviesManualDownloadsAndEnforcesPerRuleAuth() = runTest {
        val (db, dir) = createTempDb()
        val downloadsDir = File(dir, "downloads").apply { mkdirs() }
        val payload = "MEDIA_BYTES_".padEnd(128, 'A').encodeToByteArray()
        val requestedTokens = CopyOnWriteArrayList<String>()

        val okClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                req.header("X-Plex-Token")?.let { requestedTokens.add(it) }
                val body = when {
                    "/library/metadata/500/children" in url ->
                        """{"MediaContainer":{"Metadata":[
                            {"ratingKey":"501","key":"/library/metadata/501/children","type":"season","title":"Season 1","index":1}
                        ]}}"""
                    "/library/metadata/501/children" in url ->
                        """{"MediaContainer":{"Metadata":[
                            {"ratingKey":"509","key":"/library/metadata/509","type":"episode","title":"Smart Watched Ep","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":1,"viewCount":1,"Media":[{"container":"mp4","Part":[{"id":1,"key":"/library/parts/1/file.mp4","container":"mp4","size":128}]}]},
                            {"ratingKey":"510","key":"/library/metadata/510","type":"episode","title":"Manual Same Show Ep","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":2,"viewCount":1,"Media":[{"container":"mp4","Part":[{"id":2,"key":"/library/parts/2/file.mp4","container":"mp4","size":128}]}]},
                            {"ratingKey":"511","key":"/library/metadata/511","type":"episode","title":"Next Unwatched Ep","grandparentRatingKey":"500","grandparentTitle":"Show","parentIndex":1,"index":3,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":3,"key":"/library/parts/3/file.mp4","container":"mp4","size":128}]}]}
                        ]}}"""
                    "/library/metadata/900/children" in url ->
                        """{"MediaContainer":{"Metadata":[
                            {"ratingKey":"910","key":"/library/metadata/910","type":"episode","title":"Other Profile Ep","grandparentRatingKey":"900","grandparentTitle":"OtherShow","parentIndex":1,"index":1,"viewCount":0,"Media":[{"container":"mp4","Part":[{"id":9,"key":"/library/parts/9/file.mp4","container":"mp4","size":128}]}]}
                        ]}}"""
                    "/library/parts/" in url -> {
                        return@addInterceptor Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Length", payload.size.toString())
                            .body(payload.toResponseBody("video/mp4".toMediaType()))
                            .build()
                    }
                    else -> """{"MediaContainer":{}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        try {
            val baseUrl = "https://203-0-113-20.abc.plex.direct:32400"
            val cfg = PlexConfig(
                enabled = true,
                accountToken = "tok-owner",
                serverAccessToken = "tok-owner",
                ownerUserUuid = "u-owner",
                activeHomeUserUuid = "u-owner",
                homeUserTokens = mapOf("u-owner" to "tok-owner"),
                clientIdentifier = "client-iso",
                serverMachineId = "mach-A",
                wanBaseUrls = listOf(baseUrl),
            )
            db.userProfileDao().upsert(
                com.dialbird.app.data.db.UserProfileEntity(
                    id = "default",
                    name = "Owner",
                    plexHomeUserUuid = "u-owner",
                ),
            )
            db.userProfileDao().upsert(
                com.dialbird.app.data.db.UserProfileEntity(
                    id = "prof-missing",
                    name = "Missing Token User",
                    plexHomeUserUuid = "u-missing",
                ),
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "default",
                    serverMachineId = "mach-A",
                    seriesRatingKey = "500",
                    seriesTitle = "Show",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )
            db.plexDownloadRuleDao().upsert(
                PlexDownloadRuleEntity(
                    profileId = "prof-missing",
                    serverMachineId = "mach-A",
                    seriesRatingKey = "900",
                    seriesTitle = "OtherShow",
                    keepNextUnwatchedCount = 1,
                    autoDeleteWatchedAndSynced = true,
                    wifiOnly = false,
                    downloadMode = PlexDownloadMode.ORIGINAL.name,
                    enabled = true,
                ),
            )

            val downloadsPath = downloadsDir.absolutePath.toPath()
            val vodMgr = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = downloadsPath,
                httpClient = IptvHttpClient(okClient),
            )
            val smartMgr = PlexSmartDownloadManager(
                db = db,
                plexClient = PlexClient(IptvHttpClient(okClient)),
                downloadsDir = downloadsPath,
                vodDownloadManager = vodMgr,
            )

            // 1. Seed a smart-owned watched episode on Server A ("509")
            val smartFile = File(downloadsDir, "smart_a_509.mp4").apply { writeBytes(payload) }
            val smartId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-A", "u-owner", "plex_episode", "509")
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = smartId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "509",
                    seriesId = "500",
                    title = "Smart Watched Ep",
                    streamRef = "https://example.com/509.mp4",
                    localPath = smartFile.absolutePath,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-A",
                    plexUserUuid = "u-owner",
                ),
            )
            smartMgr.markSmartOwnedDownload(smartId, "default|mach-A|500")

            // 2. Seed a MANUAL episode on the SAME show & SAME server ("510")
            val manualShowFile = File(downloadsDir, "manual_a_510.mp4").apply { writeBytes(payload) }
            val manualShowId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-A", "u-owner", "plex_episode", "510")
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = manualShowId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "510",
                    seriesId = "500",
                    title = "Manual Same Show Ep",
                    streamRef = "https://example.com/510.mp4",
                    localPath = manualShowFile.absolutePath,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-A",
                    plexUserUuid = "u-owner",
                ),
            )
            smartMgr.markManualDownload(manualShowId)

            // 3. Seed a MANUAL MOVIE on Server B with the SAME numeric ratingKey ("509" AND "510")
            val serverBMovieFile = File(downloadsDir, "movie_b_509.mp4").apply { writeBytes(payload) }
            val serverBMovieId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-B", "u-owner", "plex_movie", "509")
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = serverBMovieId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_movie",
                    itemId = "509",
                    seriesId = null,
                    title = "Server B Movie 509",
                    streamRef = "https://example.com/b_509.mp4",
                    localPath = serverBMovieFile.absolutePath,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-B",
                    plexUserUuid = "u-owner",
                ),
            )

            // 4. Seed a completed episode on Server B with the SAME ratingKey & seriesId ("509", "500") but NO rule on Server B
            val serverBEpFile = File(downloadsDir, "ep_b_509.mp4").apply { writeBytes(payload) }
            val serverBEpId = VodDownloadManager.buildScopedPlexDownloadId("default", "mach-B", "u-owner", "plex_episode", "509")
            db.vodDownloadDao().upsert(
                VodDownloadEntity(
                    downloadId = serverBEpId,
                    profileId = "default",
                    sourceId = "plex",
                    itemKind = "plex_episode",
                    itemId = "509",
                    seriesId = "500",
                    title = "Server B Ep 509",
                    streamRef = "https://example.com/b_ep_509.mp4",
                    localPath = serverBEpFile.absolutePath,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    plexServerMachineId = "mach-B",
                    plexUserUuid = "u-owner",
                ),
            )

            val res = smartMgr.evaluateAndSync(cfg, baseUrl, PlexRouteTier.WAN)
            // Only smart-owned mach-A Ep 509 is pruned; manual Ep 510, Server B movie 509, and Server B episode 509 are untouched!
            assertEquals(1, res.prunedCount)
            assertEquals(1, res.enqueuedCount)
            assertNull(db.vodDownloadDao().getById(smartId))
            assertFalse(smartFile.exists())
            assertNotNull(db.vodDownloadDao().getById(manualShowId))
            assertTrue(manualShowFile.exists())
            assertNotNull(db.vodDownloadDao().getById(serverBMovieId))
            assertTrue(serverBMovieFile.exists())
            assertNotNull(db.vodDownloadDao().getById(serverBEpId))
            assertTrue(serverBEpFile.exists())

            // Unresolved profile rule ("900") MUST be skipped (never downloaded under u-owner's token!)
            assertNull(db.vodDownloadDao().findAllByItem("plex_episode", "910", "prof-missing").firstOrNull())
            assertTrue(requestedTokens.all { it == "tok-owner" })
            assertNotNull(db.vodDownloadDao().findAllByItem("plex_episode", "511", "default").firstOrNull())
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
