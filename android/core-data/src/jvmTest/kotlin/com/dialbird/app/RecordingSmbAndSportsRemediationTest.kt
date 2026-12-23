package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.HlsManifestParser
import com.dialbird.app.recording.HlsMediaPlaylist
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbRecordingStorageBase
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbTextReadResult
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.MyTeamConfig
import com.dialbird.app.sports.MyTeamsSchedulePolicy
import com.dialbird.app.sports.ProviderEvents
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.ScoreboardConfig
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.TeamCompetitor
import com.dialbird.app.sports.TeamLeagueConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingSmbAndSportsRemediationTest {

    private lateinit var tempRoot: File

    @BeforeTest
    fun setUp() {
        tempRoot = Files.createTempDirectory("dialbird-rec-smb-sports-").toFile()
        SportsConfigLoader.resetSharedCacheForTests()
    }

    @AfterTest
    fun tearDown() {
        SportsConfigLoader.resetSharedCacheForTests()
        tempRoot.deleteRecursively()
    }

    private fun validTs(packets: Int = 3, fillByte: Byte = 0x11): ByteArray =
        ByteArray(188 * packets) { idx -> if (idx % 188 == 0) 0x47 else fillByte }

    private fun fakeClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain -> handler(chain.request()) }.build()

    private fun okResponse(req: Request, body: ByteArray, code: Int = 200): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("ok")
            .body(body.toResponseBody())
            .build()

    // =========================================================================
    // 1. LiveCapture (P1-35, P1-49, P2-35)
    // =========================================================================

    @Test
    fun hlsTransientDnsOutageDoesNotSwitchFeedsDuringGrace() {
        var now = 10_000L
        var attempts = 0
        var backups = 0
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\ns.ts\n#EXT-X-ENDLIST\n".encodeToByteArray()
        val capture = LiveCapture(
            dir = File(tempRoot, "hls-outage"),
            request = ResolvedPlaybackRequest("https://live.example.invalid/stream.m3u8", "test"),
            endMs = now + 30_000L,
            client = fakeClient { req ->
                if (req.url.encodedPath.endsWith("m3u8")) okResponse(req, playlist)
                else if (++attempts < 4) throw java.net.UnknownHostException("offline")
                else okResponse(req, validTs(3))
            },
            backupRequestProvider = { backups++; null },
        ).apply {
            wallClock = { now }
            elapsedRealtimeClock = { now }
            sleepFn = { now += it }
        }
        capture.run()
        assertEquals(4, attempts)
        assertEquals(0, backups)
    }

    @Test
    fun liveCapture_naturalEndMsCompletion_doesNotThrowFailed() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val endMs = fakeWallMs + 1_000L
        val ts = validTs(4)
        val outDir = File(tempRoot, "natural-end-ts")
        val capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/stream.ts", "Dialbird/Test"),
            endMs = endMs,
            client = fakeClient { req -> okResponse(req, ts) },
            onBytesWritten = {
                // Advance wall clock past endMs WITHOUT calling stop() (natural scheduled end).
                fakeWallMs = endMs + 50L
            },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }

        val detail = capture.run()
        assertEquals("", detail)
        assertEquals(ts.size.toLong(), outDir.resolve("stream.ts").length())

        // Also verify HLS natural endMs crossing right before fetch() throws CaptureStoppedException cleanly
        var hlsWallMs = 1_700_000_000_000L
        var hlsElapsedMs = 10_000L
        val hlsEndMs = hlsWallMs + 5_000L
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            s0.ts
            #EXTINF:2.0,
            s1.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()
        val hlsDir = File(tempRoot, "natural-end-hls")
        val hlsCapture = LiveCapture(
            dir = hlsDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/live.m3u8", "Dialbird/Test"),
            endMs = hlsEndMs,
            client = fakeClient { req ->
                when (req.url.encodedPath) {
                    "/live.m3u8" -> okResponse(req, playlist)
                    "/s0.ts", "/s1.ts" -> okResponse(req, ts)
                    else -> okResponse(req, ByteArray(0), 404)
                }
            },
            onBytesWritten = { hlsWallMs = hlsEndMs + 100L },
        ).apply {
            wallClock = { hlsWallMs }
            elapsedRealtimeClock = { hlsElapsedMs }
            sleepFn = { ms -> hlsElapsedMs += ms; hlsWallMs += ms }
        }
        assertEquals("", hlsCapture.run())
        assertTrue(hlsDir.resolve("index-0.ts").isFile)
    }

    @Test
    fun liveCapture_deletesZeroByteOrphanTs_andHandlesInterruptedExceptionCleanly() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val ts = validTs(3)
        var calls = 0
        val outDir = File(tempRoot, "orphan-cleanup")
        var sawEmptyPart = false
        lateinit var capture: LiveCapture
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/stream.ts", "Dialbird/Test"),
            endMs = fakeWallMs + 30_000L,
            client = fakeClient { req ->
                calls++
                if (calls == 1) {
                    okResponse(req, ts)
                } else {
                    // Peeking must see valid TS. Fail the actual copy only after part creation.
                    val buffer = okio.Buffer().write(ts)
                    val responseBody = object : okhttp3.ResponseBody() {
                        override fun contentType(): okhttp3.MediaType? = null
                        override fun contentLength() = ts.size.toLong()
                        override fun source(): okio.BufferedSource {
                            val part = outDir.resolve("stream-1.ts")
                            if (part.isFile && part.length() == 0L) {
                                sawEmptyPart = true
                                buffer.clear() // Simulate a dropped stream between the TS probe and copy.
                            }
                            return buffer
                        }
                    }
                    okResponse(req, ts).newBuilder().body(responseBody).build()
                }
            },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms ->
                if (calls > 1) throw InterruptedException("stop worker")
                fakeWallMs += ms
                fakeElapsedMs += ms
            }
        }

        try {
            capture.run()
            assertEquals(2, calls)
            assertTrue(Thread.currentThread().isInterrupted, "interrupt flag must be restored")
            assertTrue(outDir.resolve("stream.ts").length() == ts.size.toLong())
            assertTrue(sawEmptyPart, "failure must follow creation of the empty output part")
            assertFalse(outDir.resolve("stream-1.ts").exists(), "must not leave 0-byte orphan stream-1.ts")
        } finally {
            // Clear interrupt flag so subsequent tests in the same JVM thread are unaffected
            Thread.interrupted()
        }
    }

    @Test
    fun liveCapture_http2StreamResetAndConnectionShutdown_retryTransiently() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val ts = validTs(3)
        var calls = 0
        lateinit var capture: LiveCapture
        val client = fakeClient { req ->
            when (++calls) {
                1 -> throw StreamResetException(ErrorCode.CANCEL)
                2 -> throw ConnectionShutdownException()
                else -> okResponse(req, ts)
            }
        }
        val outDir = File(tempRoot, "http2-reset")
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/stream.ts", "Dialbird/Test"),
            endMs = fakeWallMs + 30_000L,
            client = client,
            onBytesWritten = { if (it >= ts.size) capture.stop() },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }

        val detail = capture.run()
        assertTrue(detail.isNotBlank())
        assertEquals(3, calls)
        assertEquals(ts.size.toLong(), outDir.resolve("stream.ts").length())
    }

    @Test
    fun liveCapture_safSingleTrackHls_doesNotWritePhantomIndexM3u8_andAligns188Bytes() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()
        // 3 full 188-byte TS packets + 55 trailing unaligned garbage bytes
        val unalignedSeg = validTs(3) + ByteArray(55) { 0x55 }
        val extBuffer = ByteArrayOutputStream()
        val outDir = File(tempRoot, "saf-hls").apply { mkdirs() }
        lateinit var capture: LiveCapture
        val client = fakeClient { req ->
            when (req.url.encodedPath) {
                "/index.m3u8" -> okResponse(req, playlist)
                "/seg0.ts" -> okResponse(req, unalignedSeg)
                else -> okResponse(req, ByteArray(0), 404)
            }
        }
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/index.m3u8", "Dialbird/Test"),
            endMs = fakeWallMs + 30_000L,
            client = client,
            outputStreamFactory = { extBuffer },
            onBytesWritten = { if (it >= 188L * 3) capture.stop() },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }

        capture.run()
        // Must NOT create a 0-segment phantom index.m3u8 in internal dir
        assertFalse(outDir.resolve("index.m3u8").exists())
        // External output must be strictly 188-byte aligned (564 bytes, trailing 55 bytes trimmed)
        assertEquals(188 * 3, extBuffer.size())
        assertEquals(0, extBuffer.size() % 188)
    }

    @Test
    fun liveCapture_byteRangeDedupAndRingBufferSegments_areNotDropped() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val seg0 = validTs(2, fillByte = 0x21)
        val seg1 = validTs(2, fillByte = 0x22)
        val seg2 = validTs(2, fillByte = 0x23)
        val combined = seg0 + seg1 + seg2
        val byteRangePlaylist = """
            #EXTM3U
            #EXT-X-VERSION:4
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:${seg0.size}@0
            media.ts
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:${seg1.size}@${seg0.size}
            media.ts
            #EXTINF:2.0,
            #EXT-X-BYTERANGE:${seg2.size}@${seg0.size + seg1.size}
            media.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()

        var seg2Failures = 0
        val outDir = File(tempRoot, "byte-range")
        lateinit var capture: LiveCapture
        val client = fakeClient { req ->
            when (req.url.encodedPath) {
                "/br.m3u8" -> okResponse(req, byteRangePlaylist)
                "/media.ts" -> {
                    val range = req.header("Range").orEmpty()
                    val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)
                    assertNotNull(m, "expected Range header, got $range")
                    val start = m.groupValues[1].toInt()
                    val end = m.groupValues[2].toInt()
                    if (start == seg0.size + seg1.size && seg2Failures++ < 3) {
                        // Force REOPEN_ORIGIN after seg0 and seg1 have been captured!
                        okResponse(req, ByteArray(0), 503)
                    } else {
                        okResponse(req, combined.copyOfRange(start, end + 1), 206)
                    }
                }
                else -> okResponse(req, ByteArray(0), 404)
            }
        }
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/br.m3u8", "Dialbird/Test"),
            endMs = fakeWallMs + 60_000L,
            client = client,
            onBytesWritten = { if (it >= combined.size.toLong()) capture.stop() },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }

        capture.run()
        // All 3 distinct byte-ranges from the same URL must be captured with zero duplicates or drops!
        assertTrue(seg0.contentEquals(outDir.resolve("index-0.ts").readBytes()))
        assertTrue(seg1.contentEquals(outDir.resolve("index-1.ts").readBytes()))
        assertTrue(seg2.contentEquals(outDir.resolve("index-2.ts").readBytes()))
        assertFalse(outDir.resolve("index-3.ts").exists())

        // Ring-buffered rotating segment filename (live.ts reused with incrementing MEDIA-SEQUENCE) must NOT be dropped!
        var ringWallMs = 1_700_000_000_000L
        var ringElapsedMs = 10_000L
        var ringPoll = 0
        val ringDir = File(tempRoot, "ring-buffer")
        lateinit var ringCapture: LiveCapture
        ringCapture = LiveCapture(
            dir = ringDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/ring.m3u8", "Dialbird/Test"),
            endMs = ringWallMs + 60_000L,
            client = fakeClient { req ->
                when (req.url.encodedPath) {
                    "/ring.m3u8" -> {
                        val seq = 100 + ringPoll++
                        val body = """
                            #EXTM3U
                            #EXT-X-VERSION:3
                            #EXT-X-TARGETDURATION:2
                            #EXT-X-MEDIA-SEQUENCE:$seq
                            #EXTINF:2.0,
                            chunk_0.ts
                        """.trimIndent()
                        okResponse(req, body.encodeToByteArray())
                    }
                    "/chunk_0.ts" -> okResponse(req, if (ringPoll == 1) seg0 else seg1)
                    else -> okResponse(req, ByteArray(0), 404)
                }
            },
            onBytesWritten = { if (it >= (seg0.size + seg1.size).toLong()) ringCapture.stop() },
        ).apply {
            wallClock = { ringWallMs }
            elapsedRealtimeClock = { ringElapsedMs }
            sleepFn = { ms -> ringElapsedMs += ms; ringWallMs += ms }
        }
        ringCapture.run()
        assertTrue(seg0.contentEquals(ringDir.resolve("index-0.ts").readBytes()))
        assertTrue(seg1.contentEquals(ringDir.resolve("index-1.ts").readBytes()))
    }

    @Test
    fun liveCapture_tsProbeScansMidPacketOffsets_andHandlesShortHttp200Safely() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val validPackets = validTs(3, fillByte = 0x33)
        // 37 leading mid-packet garbage bytes followed by 3 valid TS packets starting at offset 37
        val midPacketPayload = ByteArray(37) { 0x12 } + validPackets
        val outDir = File(tempRoot, "mid-packet")
        lateinit var capture: LiveCapture
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/live.ts", "Dialbird/Test"),
            endMs = fakeWallMs + 30_000L,
            client = fakeClient { req -> okResponse(req, midPacketPayload) },
            onBytesWritten = { if (it >= validPackets.size) capture.stop() },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }
        capture.run()
        // Leading 37 misaligned bytes must be skipped so stream.ts begins cleanly on 0x47!
        val written = outDir.resolve("stream.ts").readBytes()
        assertEquals(0x47.toByte(), written.first())
        assertTrue(validPackets.contentEquals(written))

        // Short HTTP 200 body (< 7 bytes) must throw CaptureError(STREAM_ERROR), NOT EOFException
        val shortErr = assertFailsWith<CaptureError> {
            LiveCapture(
                dir = File(tempRoot, "short-200"),
                request = ResolvedPlaybackRequest("https://live.example.invalid/short.ts", "Dialbird/Test"),
                endMs = fakeWallMs + 30_000L,
                client = fakeClient { req -> okResponse(req, "OK".encodeToByteArray()) },
            ).apply {
                wallClock = { fakeWallMs }
                elapsedRealtimeClock = { fakeElapsedMs }
                sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
            }.run()
        }
        assertEquals(RecordingDetailCodes.STREAM_ERROR, shortErr.detailCode)
    }

    @Test
    fun liveCapture_sanitizesHeaders_pinsLanZonePolicy_andCapsUnchangedEndlistSpin() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val ts = validTs(3)
        val staticEndlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            http://192.168.1.1:80/cross-host.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()

        var playlistFetches = 0
        var seenCrossHostZone: IptvHttpClient.OriginZonePolicy? = null
        var seenUserAgent: String? = null
        var seenHeaderVal: String? = null
        val client = fakeClient { req ->
            seenUserAgent = req.header("User-Agent")
            if (req.url.host == "192.168.1.50") {
                seenHeaderVal = req.header("X-Custom")
                playlistFetches++
                okResponse(req, staticEndlist)
            } else {
                seenCrossHostZone = req.tag(IptvHttpClient.OriginZonePolicy::class.java)
                okResponse(req, ts)
            }
        }
        val outDir = File(tempRoot, "endlist-cap")
        val capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest(
                url = "http://192.168.1.50:8080/live.m3u8",
                userAgent = "Dialbird/1.0\r\nX-Injected: evil",
                headers = mapOf("X-Custom" to "ok\r\nBad: 1", "Bad Header\r\n" to "drop"),
                allowPrivateLan = true,
            ),
            endMs = fakeWallMs + 3_600_000L, // 1 hour window
            client = client,
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }

        capture.run()
        // Headers must be sanitized (no CRLF / no IllegalArgumentException)
        assertNotNull(seenUserAgent)
        assertFalse('\r' in seenUserAgent!! || '\n' in seenUserAgent!!)
        assertEquals("okBad: 1", seenHeaderVal)
        // Cross-host LAN segment must have allowPrivateLan forced to false (P1-49)
        assertNotNull(seenCrossHostZone)
        assertFalse(seenCrossHostZone!!.allowPrivateLan)
        // Must cap consecutive unchanged #EXT-X-ENDLIST reopens rather than spinning for 1 hour!
        assertTrue(playlistFetches <= 5, "expected bounded endlist fetches (<= 5), got $playlistFetches")
    }

    @Test
    fun liveCapture_targetDurationRotation_doesNotSkipTriggeringSegment() {
        var fakeWallMs = 1_700_000_000_000L
        var fakeElapsedMs = 10_000L
        val seg0 = validTs(2, fillByte = 0x41)
        val seg1 = validTs(2, fillByte = 0x42)
        val seg2 = validTs(2, fillByte = 0x43)
        val seg3 = validTs(2, fillByte = 0x44)
        var playlistPolls = 0
        val outDir = File(tempRoot, "target-rotate")
        lateinit var capture: LiveCapture
        val client = fakeClient { req ->
            when (req.url.encodedPath) {
                "/live.m3u8" -> {
                    playlistPolls++
                    val body = if (playlistPolls == 1) {
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-TARGETDURATION:2
                        #EXT-X-MEDIA-SEQUENCE:10
                        #EXTINF:2.0,
                        seg0.ts
                        """.trimIndent()
                    } else {
                        // Target duration grows and two new segments (seg1: 8s, seg2: 8s) appear
                        """
                        #EXTM3U
                        #EXT-X-VERSION:3
                        #EXT-X-TARGETDURATION:8
                        #EXT-X-MEDIA-SEQUENCE:10
                        #EXTINF:2.0,
                        seg0.ts
                        #EXTINF:8.0,
                        seg1.ts
                        #EXTINF:8.0,
                        seg2.ts
                        #EXTINF:8.0,
                        seg3.ts
                        """.trimIndent()
                    }
                    okResponse(req, body.encodeToByteArray())
                }
                "/seg0.ts" -> okResponse(req, seg0)
                "/seg1.ts" -> okResponse(req, seg1)
                "/seg2.ts" -> okResponse(req, seg2)
                "/seg3.ts" -> okResponse(req, seg3)
                else -> okResponse(req, ByteArray(0), 404)
            }
        }
        capture = LiveCapture(
            dir = outDir,
            request = ResolvedPlaybackRequest("https://live.example.invalid/live.m3u8", "Dialbird/Test"),
            endMs = fakeWallMs + 60_000L,
            client = client,
            onBytesWritten = { if (it >= (seg0.size + seg1.size + seg2.size + seg3.size).toLong()) capture.stop() },
        ).apply {
            wallClock = { fakeWallMs }
            elapsedRealtimeClock = { fakeElapsedMs }
            sleepFn = { ms -> fakeElapsedMs += ms; fakeWallMs += ms }
        }
        capture.run()

        // session-1 (outDir) has seg0; rotated session-2 must start right at seg1 (no skipped seg1/seg2!)
        val rotatedDir = outDir.resolve("session-1")
        assertTrue(seg0.contentEquals(outDir.resolve("index-0.ts").readBytes()))
        assertTrue(rotatedDir.isDirectory)
        assertTrue(seg1.contentEquals(rotatedDir.resolve("index-0.ts").readBytes()))
        assertTrue(seg2.contentEquals(rotatedDir.resolve("index-1.ts").readBytes()))
        assertTrue(seg3.contentEquals(rotatedDir.resolve("index-2.ts").readBytes()))
    }

    // =========================================================================
    // 2. SMB & Shared DVR Index (P1-36, P1-50, P2-34)
    // =========================================================================

    @Test
    fun smbHostPinning_resolvesOnce_prefersIpv4_preservesPort_andRejectsMixedRebind() {
        var calls = 0
        val dualStack = SmbRecordingStorage.resolveAndPinLanHostWithResolver("nas.local:1445") { _ ->
            calls++
            listOf(
                byteArrayOf(0xFD.toByte(), 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
                byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
            )
        }
        assertEquals(1, calls)
        assertEquals(SmbRecordingStorage.PinnedLanHostResult.Pinned("192.168.1.50:1445"), dualStack)

        // Mixed LAN + public IP (DNS rebinding attempt) must be rejected!
        val mixed = SmbRecordingStorage.resolveAndPinLanHostWithResolver("rebind.local") { _ ->
            listOf(
                byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
                byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
            )
        }
        assertEquals(SmbRecordingStorage.PinnedLanHostResult.NonLanHost, mixed)

        // IPv6 ULA with custom port stays bracketed
        val ipv6Port = SmbRecordingStorage.resolveAndPinLanHostWithResolver("[fd12::1]:1445") { null }
        assertEquals(SmbRecordingStorage.PinnedLanHostResult.Pinned("[fd12:0:0:0:0:0:0:1]:1445"), ipv6Port)
    }

    @Test
    fun smbSanitization_prefixesWin32ReservedNames_andSmb2FallbackRequiresExplicitNegotiationAndSigning() {
        for (reserved in listOf("CON", "prn", "Aux", "NUL", "COM1", "com9", "LPT1", "lpt9", "nul.extra")) {
            val safe = SmbRecordingStorage.sanitizeAsciiFileComponent(reserved, 64, "rec")
            assertTrue(safe.startsWith("rec_"), "expected prefix for $reserved, got $safe")
            val fileName = SmbRecordingStorage.sanitizeFileName(reserved)
            assertTrue(fileName.startsWith("rec_") && fileName.endsWith(".ts"), "bad fileName=$fileName")
        }
        assertEquals("CONFERENCE", SmbRecordingStorage.sanitizeAsciiFileComponent("CONFERENCE", 64, "rec"))

        // Authenticated SMB2 fallback enables signing; guest does not
        assertTrue(SmbRecordingStorage.smb2FallbackRequiresSigning("user"))
        assertFalse(SmbRecordingStorage.smb2FallbackRequiresSigning(""))
        assertFalse(SmbRecordingStorage.smb2FallbackRequiresSigning("  "))
        assertTrue(SmbRecordingStorage.buildSmbConfig(encryptData = false, signingRequired = true).isSigningRequired)
        assertFalse(SmbRecordingStorage.buildSmbConfig(encryptData = false, signingRequired = false).isSigningRequired)

        // Generic TCP reset MUST NOT trigger SMB2 fallback; explicit dialect/capability failure MAY
        assertFalse(SmbRecordingStorage.shouldAllowSmb2Fallback(SocketException("Connection reset"), allowFallback = true))
        val negotiatedErr = SmbRecordingStorageBase.SmbNegotiatedWithoutEncryptionException("SMB2_1")
        assertTrue(SmbRecordingStorage.shouldAllowSmb2Fallback(negotiatedErr, allowFallback = true))
        assertFalse(SmbRecordingStorage.shouldAllowSmb2Fallback(negotiatedErr, allowFallback = false))
    }

    @Test
    fun smbSharedDvrIndex_acceptsUppercaseUuids_stopsAdMarkersNullLoop_andEvictsHygenically() {
        val upperUuid = "ABCDEF01-2345-6789-ABCD-EF0123456789"
        val lowerUuid = upperUuid.lowercase()
        val entry = SharedNasRecordingEntry(
            id = upperUuid,
            title = "Big Game",
            channelTitle = "ESPN",
            startMs = 1_700_000_000_000L,
            endMs = 1_700_003_600_000L,
            status = Recording.COMPLETE,
            fileName = "Big_Game.ts",
            adMarkersJson = null,
            failoverCount = 1,
            originDevice = "Apple TV",
        )
        val firstPass = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = emptyList(),
            index = SharedNasDvrIndex(entries = listOf(entry)),
            subdir = "Dialbird",
            smbTargetId = "target-1",
            nowMs = 1_700_004_000_000L,
        )
        assertEquals(1, firstPass.size)
        assertEquals(lowerUuid, firstPass.single().id)

        // Existing local row has adMarkersJson populated, remote entry has null -> MUST NOT infinite-loop!
        val localWithMarkers = firstPass.single().copy(adMarkersJson = """[{"startMs":1000,"endMs":2000}]""")
        val secondPass = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = listOf(localWithMarkers),
            index = SharedNasDvrIndex(entries = listOf(entry)),
            subdir = "Dialbird",
            smbTargetId = "target-1",
            nowMs = 1_700_004_000_000L,
        )
        assertTrue(secondPass.isEmpty(), "expected zero redundant upserts when adMarkersJson is null remotely")

        // Changes to title / failoverCount / originDevice MUST be picked up!
        val updatedEntry = entry.copy(title = "Big Game OT", failoverCount = 2, originDevice = "Living Room Shield")
        val thirdPass = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = listOf(localWithMarkers),
            index = SharedNasDvrIndex(entries = listOf(updatedEntry)),
            subdir = "Dialbird",
            smbTargetId = "target-1",
            nowMs = 1_700_004_000_000L,
        )
        assertEquals(1, thirdPass.size)
        assertEquals("Big Game OT", thirdPass.single().title)
        assertEquals(2, thirdPass.single().failoverCount)
        assertEquals("Living Room Shield", thirdPass.single().originDevice)
        assertEquals(localWithMarkers.adMarkersJson, thirdPass.single().adMarkersJson)

        // >500-entry eviction preserves active recordings and evicts oldest completed + stale active rows
        val nowMs = 2_000_000_000_000L
        val activeEntry = entry.copy(
            id = "00000000-0000-0000-0000-000000000001",
            status = Recording.ACTIVE,
            startMs = nowMs - 60_000L,
            endMs = nowMs + 600_000L,
            updatedAtMs = nowMs - 1_000L,
        )
        val staleActiveEntry = entry.copy(
            id = "00000000-0000-0000-0000-000000000002",
            status = Recording.ACTIVE,
            startMs = 1_000L,
            endMs = 2_000L,
            updatedAtMs = 2_000L,
        )
        val bulk = (3..505).map { idx ->
            entry.copy(
                id = "00000000-0000-0000-0000-${idx.toString().padStart(12, '0')}",
                startMs = 10_000L + idx * 1_000L,
                endMs = 11_000L + idx * 1_000L,
                updatedAtMs = 10_000L + idx * 1_000L,
            )
        }
        val seedJson = SmbSharedDvrIndex.encodeIndex(SharedNasDvrIndex(entries = listOf(activeEntry, staleActiveEntry) + bulk))
        val newest = entry.copy(
            id = "00000000-0000-0000-0000-000000009999",
            startMs = nowMs,
            endMs = nowMs + 3_600_000L,
            updatedAtMs = nowMs,
        )
        val mergedPair = SmbSharedDvrIndex.mergeEntrySafelyWithEvicted(SmbTextReadResult.Found(seedJson), newest, nowMs)
        assertNotNull(mergedPair)
        val (mergedIdx, evicted) = mergedPair
        assertEquals(500, mergedIdx.entries.size)
        assertTrue(mergedIdx.entries.any { it.id == activeEntry.id })
        assertTrue(mergedIdx.entries.any { it.id == newest.id })
        assertTrue(evicted.any { it.id == staleActiveEntry.id })
    }

    // =========================================================================
    // 3. AutoDvrRuleEvaluator, HlsManifestParser, MultipartTimeline (P1-36, P2-34)
    // =========================================================================

    @Test
    fun autoDvr_trimsBeforeSchedule_rollsBackOnThrow_andRevalidatesFollowingTrims() = runTest {
        val nowSec = 1_700_000_000L
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://cdn.example/1.ts",
            tvgIdLower = "espn.us",
            title = "ESPN",
            bucket = "US Sports",
        )
        // Existing recording 09:00..10:00 with 5m pre and 5m post (padded 08:55..10:05)
        val existing = Recording(
            id = "rec-mid",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "ESPN",
            groupKey = "US Sports",
            feedKey = "espn",
            title = "Mid Show",
            startMs = (nowSec + 3600L - 300L) * 1000L,
            endMs = (nowSec + 7200L + 300L) * 1000L,
            status = Recording.SCHEDULED,
            detail = "",
            prePaddingMinutes = 5,
            postPaddingMinutes = 5,
        )
        // Candidate 1 (before existing): 08:00..09:00 -> trims rec-mid start; we make scheduleFn THROW on Candidate 1!
        val progBefore = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec + 600L,
            endEpochSec = nowSec + 3600L,
            title = "Target Show Before",
        )
        // Candidate 2 (after existing): 10:00..11:00 -> trims rec-mid end; MUST keep rec-mid's restored 5m pre-padding!
        val progAfter = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec + 7200L,
            endEpochSec = nowSec + 10800L,
            title = "Target Show After",
        )
        val rule = AutoDvrRuleEntity(
            id = "rule-1",
            label = "Target",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Target Show",
            prePaddingMinutes = 5,
            postPaddingMinutes = 5,
        )

        val events = mutableListOf<String>()
        var currentRecWindow = ScheduledWindowTrim(
            recordingId = existing.id,
            startMs = existing.startMs,
            endMs = existing.endMs,
            prePaddingMinutes = existing.prePaddingMinutes,
            postPaddingMinutes = existing.postPaddingMinutes,
        )

        val result = AutoDvrRuleEvaluator.evaluateAndSchedule(
            rules = listOf(rule),
            upcomingPrograms = listOf(progBefore, progAfter),
            channels = listOf(ch),
            existingRecordings = listOf(existing),
            nowSec = nowSec,
            trimFn = { trim ->
                events.add("trim:${trim.recordingId}:pre=${trim.prePaddingMinutes}:post=${trim.postPaddingMinutes}")
                currentRecWindow = trim
            },
            scheduleFn = { item, _, _ ->
                events.add("schedule:${item.title}")
                if (item.title == "Target Show Before") {
                    throw IllegalStateException("tuner full")
                }
            },
        )

        assertEquals(2, result.candidatesMatched)
        assertEquals(1, result.scheduledCount)
        assertEquals(1, result.skippedCount)
        // Order must be: trim C1 -> schedule C1 (throws) -> rollback C1 -> trim C2 (with pre=5 preserved!) -> schedule C2
        assertEquals(
            listOf(
                "trim:rec-mid:pre=0:post=5",
                "schedule:Target Show Before",
                "trim:rec-mid:pre=5:post=5",
                "trim:rec-mid:pre=5:post=0",
                "schedule:Target Show After",
            ),
            events,
        )
        assertEquals(existing.startMs, currentRecWindow.startMs)
        assertEquals(5, currentRecWindow.prePaddingMinutes)
        assertEquals(0, currentRecWindow.postPaddingMinutes)
    }

    @Test
    fun autoDvr_loadBoundedProgramsAndWinners_chunksOver500Tvgs_andDoesNotTruncateAt200() = runTest {
        val dbFile = File(tempRoot, "autodvr-chunk.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            val nowSec = 1_700_000_000L
            val src = PlaylistSourceEntity(
                id = "src-1",
                name = "Test",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            // 560 distinct channels & tvgs (> 500 chunk boundary and > 200 legacy cap!)
            val channels = (1..560).map { i ->
                ChannelEntity(
                    channelId = "ch-$i",
                    sourceId = src.id,
                    streamRef = "https://cdn.example/$i.ts",
                    tvgIdLower = "tvg-$i",
                    title = "Channel $i",
                )
            }
            val programs = (1..560).map { i ->
                EpgProgramEntity(
                    sourceId = src.id,
                    tvgIdLower = "tvg-$i",
                    startEpochSec = nowSec + (i * 60L),
                    endEpochSec = nowSec + (i * 60L) + 1800L,
                    title = "Evening News Special $i",
                )
            }
            db.runInWriteTransaction {
                db.playlistSourceDao().upsert(src)
                db.channelDao().insertBatch(channels)
                db.epgProgramDao().insertBatch(programs)
            }
            val rule = AutoDvrRuleEntity(
                id = "r-news",
                label = "News",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "Evening News",
            )
            val (loaded, winners) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                db = db,
                rules = listOf(rule),
                channels = channels,
                channelPrefs = emptyMap(),
                allSourcesById = mapOf(src.id to src),
                enabledSourcesById = mapOf(src.id to src),
                teamAliasesByQuery = emptyMap(),
                windowStartSec = nowSec,
                windowEndSec = nowSec + 86_400L,
            )
            assertEquals(560, loaded.size)
            assertEquals(560, winners.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun hlsManifestParser_tracksKeysPerKeyformat_clearsProtectionOnNone_rejectsStrayLines_andPreservesBackslash() {
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            stray-line-without-extinf.ts
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example/a\b\clear.key",KEYFORMAT="identity"
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:6.0,
            seg0.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:6.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = HlsManifestParser.parse("https://cdn.example/live/index.m3u8", manifest) as HlsMediaPlaylist
        // Stray non-# line without #EXTINF must NOT become a 0-duration segment
        assertEquals(2, parsed.segments.size)
        // Multi-key: identity AES-128 key must NOT be overwritten by FairPlay SAMPLE-AES key
        val seg0Key = parsed.segments[0].encryptionKey
        assertNotNull(seg0Key)
        assertEquals("AES-128", seg0Key.method)
        assertEquals("identity", seg0Key.keyFormat)
        // RFC 8216 §4.2: backslashes inside quoted attributes are literal, NOT escapes
        assertEquals("""https://keys.example/a\b\clear.key""", seg0Key.uri)
        // METHOD=NONE clears both segment key and playlist protectionSchemes
        assertNull(parsed.segments[1].encryptionKey)
        assertNull(parsed.protectionSchemes)
    }

    @Test
    fun multipartTimeline_parsesActualVariantUri_andHandlesUnknownPart0Safely() {
        val hlsDir = File(tempRoot, "hls-master").apply { mkdirs() }
        val variantDir = File(hlsDir, "variants").apply { mkdirs() }
        File(variantDir, "stream_high.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:5.5,
            s0.ts
            #EXTINF:4.5,
            s1.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        val masterFile = File(hlsDir, "master.m3u8").apply {
            writeText(
                """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=1200000
                variants/stream_low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=4800000
                variants/stream_high.m3u8
                """.trimIndent(),
            )
        }
        val durationMs = MultipartTimeline.parseLocalHlsDurationMsPath(masterFile.absolutePath.toPath(), FileSystem.SYSTEM)
        assertEquals(10_000L, durationMs)

        // Multi-part timeline with unknown part 0 duration (-1L) fails closed for >0 seek, allows 0L
        val multiUnknown = MultipartTimeline(longArrayOf(-1L, 60_000L))
        assertNull(multiUnknown.resolvePartAndOffset(120_000L))
        assertEquals(0 to 0L, multiUnknown.resolvePartAndOffset(0L))
        // Single-part timeline with unknown duration still maps cleanly to part 0
        val singleUnknown = MultipartTimeline(longArrayOf(-1L))
        assertEquals(0 to 45_000L, singleUnknown.resolvePartAndOffset(45_000L))
    }

    // =========================================================================
    // 4. Sports Subsystem (P1-38, P2-37, P2-38)
    // =========================================================================

    @Test
    fun guideSummaryCache_delayMillisAvoidsUnderflow_andRefreshRollsBackOnThrow() {
        val ch1 = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "u1", title = "One")
        val ch2 = ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "u2", title = "Two")
        val cache = GuideSummaryCache(listOf(ch1, ch2))

        // Before first refresh (nextRefresh == Long.MIN_VALUE), delayMillis must return 1_000L (NOT 60_000L underflow!)
        assertEquals(1_000L, cache.delayMillis(1_700_000_000L))

        val p1 = EpgProgramEntity(sourceId = "s1", tvgIdLower = "c1", startEpochSec = 100L, endEpochSec = 200L, title = "Show 1", description = "long desc")
        val initial = cache.refresh(110L) { _, _, _ -> mapOf("c1" to listOf(p1)) }
        assertNotNull(initial)
        assertEquals("", initial["c1"]?.single()?.description)

        // If load throws on a later refresh, internal state must remain untouched (no half-updated cache)
        assertFailsWith<IllegalStateException> {
            cache.refresh(210L) { _, _, _ -> throw IllegalStateException("db busy") }
        }
        // Subsequent retry at the same timestamp MUST still execute and succeed
        val p2 = EpgProgramEntity(sourceId = "s1", tvgIdLower = "c1", startEpochSec = 200L, endEpochSec = 300L, title = "Show 2")
        val retried = cache.refresh(210L) { _, _, _ -> mapOf("c1" to listOf(p2)) }
        assertNotNull(retried)
        assertEquals("Show 2", retried["c1"]?.single()?.title)
    }

    @Test
    fun espnClient_validatesSportPath_rechecksBackoffUnderSemaphore_gatesSec_andParsesBoxScoreObjectScores() = runTest {
        val fetchedUrls = mutableListOf<String>()
        val httpCalls = AtomicInteger(0)
        var nowMs = 1_700_000_000_000L
        val client = EspnClient(
            nowMillis = { nowMs },
            baseRateLimitBackoffMs = 60_000L,
            jitterMsProvider = { 0L },
            textFetcher = { url ->
                fetchedUrls.add(url)
                val n = httpCalls.incrementAndGet()
                if (n == 1) {
                    delay(10)
                    throw IOException("HTTP/2 429 Too Many Requests")
                }
                delay(10)
                """{"events":[]}"""
            },
        )

        // Unsafe sportPath must be rejected without issuing any HTTP request
        val unsafeSb = ScoreboardConfig(key = "bad", label = "Bad", sportPath = "../admin/secret")
        client.fetchMyTeamsAndLeague(emptyList(), unsafeSb, listOf(unsafeSb), forceRefresh = true)
        assertTrue(fetchedUrls.isEmpty())

        // Rate-limit backoff must re-check inside Semaphore(4) and match status code robustly
        assertEquals(429, EspnClient.extractRateLimitHttpCode(IOException("HTTP/2 429")))
        assertEquals(403, EspnClient.extractRateLimitHttpCode(IOException("statusCode=403")))

        val validSb = ScoreboardConfig(key = "nba", label = "NBA", sportPath = "basketball/nba")
        // 3 days share bucket "scoreboard:nba"; once day 1 returns 429, backoff engages
        client.fetchMyTeamsAndLeague(emptyList(), validSb, listOf(validSb), forceRefresh = true)
        assertTrue(client.isEndpointBackedOff("scoreboard:nba"))
        val callsAfterFirst = httpCalls.get()
        // Immediate second fetch must make 0 calls because bucket is backed off
        client.fetchMyTeamsAndLeague(emptyList(), validSb, listOf(validSb), forceRefresh = true)
        assertEquals(callsAfterFirst, httpCalls.get())

        // Blank espnId must NOT wildcard-match, duplicate leagues must dedup, and conferenceId="8" must NOT flag isSec on NFL!
        val nflJson = """
            {
              "events": [
                {
                  "id": "401",
                  "date": "2026-10-10T17:00Z",
                  "name": "Team A at Team B",
                  "competitions": [{
                    "competitors": [
                      {"homeAway": "home", "team": {"id": "10", "displayName": "Team B", "conferenceId": "8"}, "score": "14"},
                      {"homeAway": "away", "team": {"id": "", "displayName": "Team A"}, "score": "7"}
                    ]
                  }]
                }
              ]
            }
        """.trimIndent()
        val blankTeam = MyTeamConfig(
            key = "blank_team",
            displayName = "Blank",
            shortName = "Blank",
            badgeCode = "BLK",
            leagues = listOf(TeamLeagueConfig("nfl", "football/nfl", "")),
        )
        val dupTeam = MyTeamConfig(
            key = "real_team",
            displayName = "Team B",
            shortName = "B",
            badgeCode = "TB",
            leagues = listOf(
                TeamLeagueConfig("nfl", "football/nfl", "10"),
                TeamLeagueConfig("nfl", "football/nfl", "10"),
            ),
        )
        val nflEvents = client.parseScoreboardJson(nflJson, "nfl", "NFL", listOf(blankTeam, dupTeam))
        assertEquals(1, nflEvents.size)
        assertFalse(nflEvents.single().isSec, "NFL conferenceId=8 must NOT set isSec=true")
        assertEquals(listOf("real_team"), nflEvents.single().myTeamKeys)

        val cfbEvents = client.parseScoreboardJson(nflJson, "cfb", "CFB", emptyList())
        assertTrue(cfbEvents.single().isSec, "CFB conferenceId=8 MUST set isSec=true")

        // BoxScore: JsonObject score + unmatched playersArr indexed 0->away, 1->home
        val boxJson = """
            {
              "header": {
                "competitions": [{
                  "competitors": [
                    {"homeAway": "away", "team": {"id": "100", "displayName": "Away FC", "abbreviation": "AWY"}, "score": {"displayValue": "21"}},
                    {"homeAway": "home", "team": {"id": "200", "displayName": "Home FC", "abbreviation": "HOM"}, "score": {"value": "24"}}
                  ]
                }]
              },
              "boxscore": {
                "players": [
                  {"team": {"id": "9991"}, "statistics": [{"name": "passing", "labels": ["YDS"], "athletes": [{"athlete": {"id": "a1", "displayName": "Away QB"}, "stats": ["250"]}]}]},
                  {"team": {"id": "9992"}, "statistics": [{"name": "passing", "labels": ["YDS"], "athletes": [{"athlete": {"id": "h1", "displayName": "Home QB"}, "stats": ["310"]}]}]}
                ]
              }
            }
        """.trimIndent()
        val box = client.parseBoxScoreJson(boxJson, "nfl_401", "401", "nfl", fetchedAtMs = nowMs)
        assertEquals("21", box.awayTeam?.score)
        assertEquals("24", box.homeTeam?.score)
        assertEquals("Away QB", box.awayTeam?.playerCategories?.single()?.athletes?.single()?.displayName)
        assertEquals("Home QB", box.homeTeam?.playerCategories?.single()?.athletes?.single()?.displayName)
    }

    @Test
    fun sportsChannelMatcher_enforcesCatchupExpiry_reSortsHealthyPeer_excludesHiddenPool_andWordMatchesNetwork() {
        val nowSec = 1_700_500_000L
        val src = PlaylistSourceEntity(
            id = "src-1",
            name = "Main",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            priority = 1,
        )
        val srcBackup = src.copy(id = "src-2", name = "Backup", priority = 2)

        val primaryDead = ChannelEntity(
            channelId = "espn-dead",
            sourceId = src.id,
            streamRef = "xtream:live:1",
            tvgIdLower = "espn.us",
            title = "ESPN HD",
            bucket = "US Sports",
            network = "ESPN",
            canonicalKey = "espn_us",
            visibility = "visible",
            hasCatchup = true,
            catchupDays = 1, // 1-day catchup!
            normBlob = SmartChannelMapper.normalizeSearchBlob("ESPN HD"),
            paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob("ESPN HD")} ",
        )
        val peerHealthy = primaryDead.copy(
            channelId = "espn-peer",
            sourceId = srcBackup.id,
            streamRef = "xtream:live:2",
            network = "", // Not in visibleByNetwork; reached ONLY via getFailoverPeers!
            visibility = "standby",
            hasCatchup = true,
            catchupDays = 7, // 7-day catchup covers older completed game!
        )
        val hiddenPoolCbs = ChannelEntity(
            channelId = "hidden-cbs",
            sourceId = src.id,
            streamRef = "xtream:live:3",
            tvgIdLower = "wcbs.us",
            title = "WCBS CBS 2 New York",
            bucket = "Hidden US Affiliates",
            callSign = "WCBS",
            network = "CBS",
            visibility = "hidden_pool",
            normBlob = SmartChannelMapper.normalizeSearchBlob("WCBS CBS 2 New York"),
            paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob("WCBS CBS 2 New York")} ",
        )
        val cbssnChannel = ChannelEntity(
            channelId = "cbssn-ch",
            sourceId = src.id,
            streamRef = "xtream:live:4",
            title = "WCBS CBSSN HD",
            bucket = "Local TV",
            callSign = "WCBS",
            network = "CBSSN",
            visibility = "visible",
            normBlob = SmartChannelMapper.normalizeSearchBlob("WCBS CBSSN HD"),
            paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob("WCBS CBSSN HD")} ",
        )
        val espnDeportes = ChannelEntity(
            channelId = "espn-dep",
            sourceId = src.id,
            streamRef = "xtream:live:5",
            tvgIdLower = "espndep.us",
            title = "ESPN Deportes HD",
            bucket = "US Sports",
            network = "ESPN",
            visibility = "visible",
            normBlob = SmartChannelMapper.normalizeSearchBlob("ESPN Deportes HD"),
            paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob("ESPN Deportes HD")} ",
        )

        // Completed game 3 days ago: expired on primaryDead (1d catchup), valid on peerHealthy (7d catchup)
        val threeDaysAgo = nowSec - (3L * 86_400L)
        val epgProg = EpgProgramEntity(
            sourceId = src.id,
            tvgIdLower = "espn.us",
            startEpochSec = threeDaysAgo,
            endEpochSec = threeDaysAgo + 7200L,
            title = "Bulls at Celtics",
            normBlob = SmartChannelMapper.normalizeSearchBlob("Chicago Bulls Boston Celtics"),
        )
        val hiddenConfirmed = epgProg.copy(tvgIdLower = "wcbs.us")
        val depConfirmed = epgProg.copy(tvgIdLower = "espndep.us")

        val healthStore = FeedHealthStore().apply {
            recordFailure(primaryDead.channelId, primaryDead.title, hardDead = true, nowMs = nowSec * 1000L)
        }
        val idx = SportsChannelMatcher.CatalogIndex(
            channels = listOf(primaryDead, peerHealthy, hiddenPoolCbs, cbssnChannel, espnDeportes),
            sourcesById = mapOf(src.id to src, srcBackup.id to srcBackup),
            epgBySourceAndTvgIdLower = mapOf(
                (src.id to "espn.us") to listOf(epgProg),
                (srcBackup.id to "espn.us") to listOf(epgProg),
                (src.id to "wcbs.us") to listOf(hiddenConfirmed),
                (src.id to "espndep.us") to listOf(depConfirmed),
            ),
            epgByTvgIdLower = mapOf(
                "espn.us" to listOf(epgProg),
                "wcbs.us" to listOf(hiddenConfirmed),
                "espndep.us" to listOf(depConfirmed),
            ),
        )
        // hidden_pool must be excluded from visibleByNetwork
        assertTrue(idx.visibleByNetwork["CBS"].orEmpty().none { it.channelId == hiddenPoolCbs.channelId })

        val matcher = SportsChannelMatcher(
            myTeams = emptyList(),
            dmaDirectory = mapOf("NEW_YORK" to mapOf("CBS" to listOf("WCBS"))),
            feedHealthStore = healthStore,
        )
        val completedGame = GameEventItem(
            gameId = "nba_1",
            league = "nba",
            leagueLabel = "NBA",
            title = "Chicago Bulls at Boston Celtics",
            startTs = threeDaysAgo,
            isLive = false,
            isCompleted = true,
            homeTeam = TeamCompetitor("2", "Boston Celtics", "Celtics", "BOS", "New York", "Celtics"),
            awayTeam = TeamCompetitor("4", "Chicago Bulls", "Bulls", "CHI", "Chicago", "Bulls"),
            broadcastNetworks = listOf("ESPN", "CBS"),
        )
        val matched = matcher.matchFeeds(completedGame, idx, nowMs = nowSec * 1000L)

        // Healthy failover peer must be sorted AHEAD of hard-dead primaryDead!
        assertEquals(peerHealthy.channelId, matched.primaryChannelId)
        assertEquals(peerHealthy.channelId, matched.feeds.first().channelId)
        // Catch-up must skip expired 1-day primaryDead and link valid 7-day peerHealthy!
        assertEquals(peerHealthy.channelId, matched.catchupChannelId)
        assertEquals(epgProg, matched.catchupProgram)
        // hidden_pool, ESPN Deportes (rejected by OTHER_ESPN_FEED even with confirmed EPG!), and CBSSN ("CBS" substring) must NOT match
        val matchedIds = matched.feeds.map { it.channelId }.toSet()
        assertFalse(hiddenPoolCbs.channelId in matchedIds)
        assertFalse(espnDeportes.channelId in matchedIds)
        assertFalse(cbssnChannel.channelId in matchedIds)
    }

    @Test
    fun sportsModels_protectsLiveCopy_tightensVerifiedTier_andFormats1088p() {
        val nowSec = 1_700_000_000L
        val liveOneFeed = GameEventItem(
            gameId = "g1",
            league = "nba",
            title = "Live Game",
            startTs = nowSec - 600L,
            isLive = true,
            feeds = listOf(GameFeedOption("c1", "s1", "ESPN", carriageConfidence = "confirmed_xmltv", rankTier = 1)),
        )
        val nonLiveMoreFeeds = liveOneFeed.copy(
            isLive = false,
            feeds = listOf(
                GameFeedOption("c1", "s1", "ESPN", carriageConfidence = "confirmed_xmltv", rankTier = 1),
                GameFeedOption("c2", "s1", "TNT", carriageConfidence = "network_suggestion", rankTier = 3),
            ),
        )
        val teamCard = MyTeamCard(
            key = "t1",
            displayName = "Team 1",
            shortName = "T1",
            badgeCode = "T1",
            liveGame = liveOneFeed,
            upcoming14d = listOf(nonLiveMoreFeeds),
        )
        val collected = MyTeamsSchedulePolicy.collectTeamUpcomingGames(teamCard, nowEpochSec = nowSec)
        assertTrue(collected.single().isLive, "non-live copy with more feeds must NOT overwrite live game")
        val sched = MyTeamsSchedulePolicy.buildSchedule(listOf(teamCard), nowEpochSec = nowSec, timeZoneId = "UTC")
        assertTrue(sched.gamesToday.single().game.isLive)

        // rankTier = 99 default must NOT pass isVerifiedLiveBroadcast
        assertFalse(GameScorecardPolicy.isVerifiedLiveBroadcast(GameFeedOption("c1", "s1", "Ch", carriageConfidence = "confirmed_xmltv", rankTier = 99)))
        assertFalse(GameScorecardPolicy.isVerifiedLiveBroadcast(GameFeedOption("c1", "s1", "Ch", carriageConfidence = "confirmed_xmltv", rankTier = 5)))
        assertTrue(GameScorecardPolicy.isVerifiedLiveBroadcast(GameFeedOption("c1", "s1", "Ch", carriageConfidence = "confirmed_xmltv", rankTier = 1)))

        // 1088p macroblock-aligned height must format as FHD / FHD60
        assertEquals("FHD60", ChannelDirectoryPolicy.formatQualityBadge(1088, 2))
        assertEquals("FHD", ChannelDirectoryPolicy.formatQualityBadge(1088, 1))
        assertEquals("HD60", ChannelDirectoryPolicy.formatQualityBadge(728, 2))
    }

    @Test
    fun sportsConfigLoader_isolatesInstanceCaches_boundsEntityCache_uppercasesDma_andHonorsSeedVersion() = runTest {
        val jsonA = """{"regions":[{"key":"boston","display_name":"Boston","region":"NE","call_signs":{"CBS":["WBZ"]}}],"dma_directory":{"new_york":{"CBS":["WCBS"]}},"my_teams":[{"key":"t1","display_name":"Team One","short_name":"One","badge_code":"T1"},{"key":"t2","display_name":"Team Two","short_name":"Two","badge_code":"T2"}]}"""
        val jsonB = """{"regions":[{"key":"chicago","display_name":"Chicago","region":"MW","call_signs":{"CBS":["WBBM"]}}]}"""
        val loaderA = SportsConfigLoader(rawConfigProvider = { jsonA })
        val loaderB = SportsConfigLoader(rawConfigProvider = { jsonB })

        val bundleA = loaderA.loadBundledConfig()
        val bundleB = loaderB.loadBundledConfig()
        assertEquals("boston", bundleA.regions.single().key)
        assertEquals("chicago", bundleB.regions.single().key)

        // buildEffectiveDmaDirectory must uppercase dmaDirectory keys
        val dma = loaderA.buildEffectiveDmaDirectory(bundleA)
        assertEquals(listOf("WCBS"), dma["NEW_YORK"]?.get("CBS"))
        assertEquals(listOf("WBZ"), dma["BOSTON"]?.get("CBS"))

        // entityToConfig ignores enabled/sortOrder in cache key and caps cache size
        SportsConfigLoader.resetSharedCacheForTests()
        val e1 = MyTeamEntity(teamKey = "k1", displayName = "A", shortName = "A", badgeCode = "A", enabled = false, sortOrder = 0)
        val e1Toggled = e1.copy(enabled = true, sortOrder = 9)
        loaderA.entityToConfig(e1)
        loaderA.entityToConfig(e1Toggled)
        assertEquals(1, SportsConfigLoader.entityConfigCacheSizeForTests())
        for (i in 1..600) {
            loaderA.entityToConfig(e1.copy(teamKey = "team-$i"))
        }
        assertTrue(SportsConfigLoader.entityConfigCacheSizeForTests() <= SportsConfigLoader.MAX_ENTITY_CONFIG_CACHE_ENTRIES)

        // ensureTeamsSeeded relies on seedVersion and does NOT resurrect user-deleted teams
        val dbFile = File(tempRoot, "seed-teams.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            val prefs = InMemoryPreferencesStore()
            val seededLoader = SportsConfigLoader(rawConfigProvider = { jsonA }, prefs = prefs, seedVersion = 1)
            seededLoader.ensureTeamsSeeded(db)
            assertEquals(2, db.myTeamDao().count())
            // User deletes t2
            db.myTeamDao().deleteByKey("t2")
            assertEquals(1, db.myTeamDao().count())
            // Re-running with same seedVersion must NOT resurrect t2!
            seededLoader.ensureTeamsSeeded(db)
            assertEquals(1, db.myTeamDao().count())
            assertEquals(listOf("t1"), db.myTeamDao().getAllKeys())
        } finally {
            db.close()
        }
    }

    @Test
    fun scoreAlertMonitor_preservesBaselineAcrossPollBlip_andAlertsWalkOffCompletion() {
        val monitor = ScoreAlertMonitor(cooldownMs = 15_000L, staleAfterMs = 300_000L, disappearGraceMs = 150_000L)
        fun game(id: String, away: String, home: String, live: Boolean = true, completed: Boolean = false) = GameEventItem(
            gameId = id,
            league = "nba",
            leagueLabel = "NBA",
            isLive = live,
            isCompleted = completed,
            statusDetail = if (completed) "Final" else "Q4 0:02",
            myTeamKeys = listOf("bos"),
            awayTeam = TeamCompetitor(abbreviation = "LAL", score = away),
            homeTeam = TeamCompetitor(abbreviation = "BOS", score = home),
        )

        // Seed live 100-100 at t=1s
        assertNull(monitor.evaluate(listOf(game("g1", "100", "100")), enabled = true, myTeamKeys = setOf("bos"), nowMs = 1_000L))
        // Transient poll blip: game disappears for 60s (< 150s grace) -> baseline preserved
        assertNull(monitor.evaluate(emptyList(), enabled = true, myTeamKeys = setOf("bos"), nowMs = 60_000L))
        // Game reappears at t=90s as 100-103 and FINAL (buzzer-beater!) -> MUST fire alert once!
        val buzzerBeater = monitor.evaluate(
            listOf(game("g1", "100", "103", live = false, completed = true)),
            enabled = true,
            myTeamKeys = setOf("bos"),
            nowMs = 90_000L,
        )
        assertNotNull(buzzerBeater)
        assertEquals("LAL 100 - 103 BOS", buzzerBeater.headline)
        // Subsequent poll with same completed game must NOT re-alert
        assertNull(
            monitor.evaluate(
                listOf(game("g1", "100", "103", live = false, completed = true)),
                enabled = true,
                myTeamKeys = setOf("bos"),
                nowMs = 120_000L,
            ),
        )

        // Disappearance past grace window (>= 150s) evicts baseline cleanly so reappearance seeds silently
        assertNull(monitor.evaluate(listOf(game("g2", "10", "10")), enabled = true, myTeamKeys = setOf("bos"), nowMs = 200_000L))
        assertNull(monitor.evaluate(emptyList(), enabled = true, myTeamKeys = setOf("bos"), nowMs = 360_000L))
        assertNull(monitor.evaluate(listOf(game("g2", "20", "10")), enabled = true, myTeamKeys = setOf("bos"), nowMs = 370_000L))
    }

    @Test
    fun providerEvents_deduplicatesEpgVsNonEpg_andFeedHealthStoreCapsDeque() {
        val nowSec = 200_000L
        val nonEpg = ChannelEntity(
            channelId = "ppv-no-epg",
            sourceId = "s1",
            streamRef = "xtream:live:1",
            title = "PPV 01: Fury vs Usyk HD",
            rawGroup = "PPV Events",
            visibility = "visible",
            heightPx = 720,
            fpsTier = 1,
        )
        val epgChan = ChannelEntity(
            channelId = "ppv-epg",
            sourceId = "s1",
            streamRef = "xtream:live:2",
            title = "ESPN+ 01: Fury vs Usyk FHD",
            rawGroup = "PPV Events",
            visibility = "visible",
            heightPx = 1080,
            fpsTier = 2,
            hasCatchup = true,
            catchupDays = 3,
        )
        val liveProg = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "ppv",
            startEpochSec = nowSec - 1_000L,
            endEpochSec = nowSec + 3_000L,
            title = "Fury vs Usyk",
        )
        // Non-EPG channel first, EPG channel second -> must still fold into ONE live card with EPG channel primary!
        val cards = ProviderEvents.discover(
            channels = listOf(nonEpg, epgChan),
            programs = mapOf(epgChan.channelId to listOf(liveProg)),
            now = nowSec,
        )
        assertEquals(1, cards.size)
        assertTrue(cards.single().isLive)
        assertEquals(2, cards.single().feeds.size)
        assertEquals(epgChan.channelId, cards.single().primaryChannelId)
        assertEquals("", cards.single().statusDetail)

        // FeedHealthStore caps recentFailuresMs deque at 32 even under a failure storm
        val health = FeedHealthStore()
        for (i in 1..200) {
            health.recordFailure("storm-ch", "Storm", nowMs = 1_000_000L + i * 10L)
        }
        val (tier, recentCount) = health.healthTier("storm-ch", nowMs = 1_005_000L)
        assertEquals(2, tier)
        assertTrue(recentCount <= 32, "expected capped failure deque (<= 32), got $recentCount")
    }

    @Test
    fun m125_homeMarketAffiliateOutranksGenericAffiliatesIn18FeedList() {
        val nowSec = 1_700_500_000L
        val srcHighPrio = PlaylistSourceEntity(
            id = "src-1",
            name = "Primary",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            priority = 1,
        )
        val srcLowerPrio = srcHighPrio.copy(id = "src-2", name = "Secondary", priority = 2)

        val genericAffiliates = (1..18).map { idx ->
            val title = "Generic CBS $idx HD"
            ChannelEntity(
                channelId = "generic-cbs-$idx",
                sourceId = srcHighPrio.id,
                streamRef = "xtream:live:$idx",
                title = title,
                bucket = "Local TV",
                network = "CBS",
                visibility = "visible",
                normBlob = SmartChannelMapper.normalizeSearchBlob(title),
                paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob(title)} ",
            )
        }
        val homeTitle = "WCBS CBS 2 New York"
        val homeAffiliate = ChannelEntity(
            channelId = "home-wcbs",
            sourceId = srcLowerPrio.id,
            streamRef = "xtream:live:99",
            title = homeTitle,
            bucket = "Local TV",
            callSign = "WCBS",
            network = "CBS",
            visibility = "visible",
            normBlob = SmartChannelMapper.normalizeSearchBlob(homeTitle),
            paddedBlob = " ${SmartChannelMapper.normalizeSearchBlob(homeTitle)} ",
        )

        val idx = SportsChannelMatcher.CatalogIndex(
            channels = genericAffiliates + homeAffiliate,
            sourcesById = mapOf(srcHighPrio.id to srcHighPrio, srcLowerPrio.id to srcLowerPrio),
            epgBySourceAndTvgIdLower = emptyMap(),
            epgByTvgIdLower = emptyMap(),
        )
        val matcher = SportsChannelMatcher(
            myTeams = emptyList(),
            dmaDirectory = mapOf("NEW_YORK" to mapOf("CBS" to listOf("WCBS"))),
        )
        val game = GameEventItem(
            gameId = "nfl_1",
            league = "nfl",
            leagueLabel = "NFL",
            title = "Buffalo Bills at New York Jets",
            startTs = nowSec,
            isLive = true,
            homeTeam = TeamCompetitor("20", "New York Jets", "Jets", "NYJ", "New York", "Jets"),
            awayTeam = TeamCompetitor("2", "Buffalo Bills", "Bills", "BUF", "Buffalo", "Bills"),
            broadcastNetworks = listOf("CBS"),
        )

        val matched = matcher.matchFeeds(game, idx, nowMs = nowSec * 1000L)
        assertEquals(18, matched.feeds.size)
        assertEquals("home-wcbs", matched.primaryChannelId)
        assertEquals("home-wcbs", matched.feeds.first().channelId)
        assertEquals("inferred_home_dma", matched.feeds.first().carriageConfidence)
        assertEquals(3, matched.feeds.first().rankTier)
        assertTrue(matched.feeds.drop(1).all { it.carriageConfidence == "network_suggestion" && it.rankTier == 4 })
    }
}
