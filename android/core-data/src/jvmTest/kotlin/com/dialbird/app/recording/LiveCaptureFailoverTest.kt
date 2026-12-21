package com.dialbird.app.recording

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertFailsWith

class LiveCaptureFailoverTest {
    @get:Rule val scratch = TemporaryFolder()

    private class VirtualClock(
        var elapsedMs: Long = 10_000L,
        var wallMs: Long = 1_700_000_000_000L,
    ) {
        fun attach(capture: LiveCapture): LiveCapture = capture.apply {
            elapsedRealtimeClock = { elapsedMs }
            wallClock = { wallMs }
            sleepFn = { ms ->
                val step = ms.coerceAtLeast(1L)
                elapsedMs += step
                wallMs += step
            }
        }
    }

    @Test
    fun transientFailureStopsAfterAllDistinctFeedsExhaustRetries() {
        val clock = VirtualClock()
        val primary = request("primary")
        val backup = request("backup")
        val fallbacks = listOf(primary, backup, backup).iterator()
        val visited = mutableListOf<String>()
        val client = fakeClient { host, _ ->
            visited += host
            503 to ByteArray(0)
        }
        val capture = clock.attach(
            LiveCapture(
                dir = scratch.newFolder(),
                request = primary,
                endMs = clock.wallMs + 30_000,
                client = client,
                backupRequestProvider = { if (fallbacks.hasNext()) fallbacks.next() else null },
                reconnectOutageBudgetMs = 0L,
            ),
        )

        val failure = assertFailsWith<CaptureError> { capture.run() }
        assertEquals(RecordingDetailCodes.STREAM_ERROR, failure.detailCode)
        assertEquals(List(3) { "primary.example.invalid" } + List(3) { "backup.example.invalid" }, visited)
    }

    @Test
    fun permanentErrorsAdvanceToThirdFeedAndKeepItsMedia() {
        val clock = VirtualClock()
        val fallbacks = listOf(request("backup"), request("extra")).iterator()
        val visited = mutableListOf<String>()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        val client = fakeClient { host, _ ->
            visited += host
            if (host == "extra.example.invalid") 200 to ts else 404 to ByteArray(0)
        }
        lateinit var capture: LiveCapture
        var written = 0L
        capture = clock.attach(
            LiveCapture(
                dir = scratch.newFolder(),
                request = request("primary"),
                endMs = clock.wallMs + 30_000,
                client = client,
                backupRequestProvider = { if (fallbacks.hasNext()) fallbacks.next() else null },
                onBytesWritten = { bytes ->
                    written = bytes
                    capture.stop()
                },
            ),
        )
        capture.run()
        assertEquals(listOf("primary.example.invalid", "backup.example.invalid", "extra.example.invalid"), visited)
        assertTrue(written >= ts.size)
    }

    @Test
    fun completedPlaylistIsFetchedOnceEvenWhenSegmentUrlsRotate() {
        for (rotate in listOf(false, true)) {
            val clock = VirtualClock()
            val dir = scratch.newFolder()
            val ts = ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else 0x22 }
            var manifests = 0
            var segments = 0
            val capture = clock.attach(
                LiveCapture(
                    dir = dir,
                    request = request("primary", "guide.m3u8"),
                    endMs = clock.wallMs + 60_000L,
                    client = fakeClient { _, path ->
                        if (path == "/guide.m3u8") {
                            manifests++
                            val revision = if (rotate) manifests else 1
                            200 to """
                                #EXTM3U
                                #EXT-X-TARGETDURATION:2
                                #EXT-X-MEDIA-SEQUENCE:40
                                #EXTINF:2,
                                clip.ts?v=$revision
                                #EXT-X-ENDLIST
                            """.trimIndent().encodeToByteArray()
                        } else {
                            segments++
                            200 to ts
                        }
                    },
                ),
            )
            capture.run()
            assertEquals(1, manifests)
            assertEquals(1, segments)
            assertTrue(dir.walk().single { it.extension == "ts" }.readBytes().contentEquals(ts))
            assertEquals("#EXT-X-ENDLIST", dir.resolve("index.m3u8").readLines().last())
        }
    }

    @Test
    fun signedPlaylistRetryResumesAtFailedSequenceAndKeepsTheOriginalPrefix() =
        verifyFiniteRetry(resetSequence = false)

    @Test
    fun renumberedEndListResumesAfterTheLastWrittenSegment() =
        verifyFiniteRetry(resetSequence = true)

    private fun verifyFiniteRetry(resetSequence: Boolean) {
        val clock = VirtualClock()
        val dir = scratch.newFolder()
        var manifests = 0
        var firstRequests = 0
        val first = ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else 0x11 }
        val last = ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else 0x33 }
        val capture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary", "guide.m3u8"),
                endMs = clock.wallMs + 60_000L,
                client = fakeClient { _, path ->
                    when (path) {
                        "/guide.m3u8" -> {
                            manifests++
                            val sequence = if (resetSequence && manifests > 1) 0 else 40
                            val revision = if (resetSequence) 1 else manifests
                            200 to """
                                #EXTM3U
                                #EXT-X-TARGETDURATION:2
                                #EXT-X-MEDIA-SEQUENCE:$sequence
                                #EXTINF:2,
                                first.ts?v=$revision
                                #EXTINF:2,
                                last.ts?v=$revision
                                #EXT-X-ENDLIST
                            """.trimIndent().encodeToByteArray()
                        }
                        "/first.ts" -> {
                            firstRequests++
                            200 to first
                        }
                        else -> if (manifests == 1) 503 to ByteArray(0) else 200 to last
                    }
                },
            ),
        )
        capture.run()
        assertEquals(2, manifests)
        assertEquals(1, firstRequests)
        assertTrue(dir.resolve("index-0.ts").readBytes().contentEquals(first))
        assertTrue(dir.resolve("index-1.ts").readBytes().contentEquals(last))
        assertEquals(2, dir.walk().count { it.extension == "ts" })
    }

    @Test
    fun hlsSegmentRetriesStopOnLastFeedAndKeepEarlierMedia() {
        val clock = VirtualClock()
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            playable.ts
            #EXTINF:2.0,
            unavailable.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        val visited = mutableListOf<Pair<String, String>>()
        val client = fakeClient { host, path ->
            visited += host to path
            when (path) {
                "/guide.m3u8" -> 200 to playlist
                "/playable.ts" -> 200 to ts
                else -> 503 to ByteArray(0)
            }
        }
        val candidates = listOf(request("backup", "guide.m3u8")).iterator()
        var written = 0L
        val capture = clock.attach(
            LiveCapture(
                dir = scratch.newFolder(),
                request = request("primary", "guide.m3u8"),
                endMs = clock.wallMs + 30_000,
                client = client,
                backupRequestProvider = { if (candidates.hasNext()) candidates.next() else null },
                onBytesWritten = { written = it },
                reconnectOutageBudgetMs = 0L,
            ),
        )

        assertTrue(capture.run().isNotBlank())
        assertTrue(written >= ts.size)
        assertEquals(
            listOf("primary.example.invalid", "backup.example.invalid"),
            visited.filter { it.second == "/guide.m3u8" }.map { it.first },
        )
        assertEquals(
            List(3) { "primary.example.invalid" } + List(3) { "backup.example.invalid" },
            visited.filter { it.second == "/unavailable.ts" }.map { it.first },
        )
    }

    @Test
    fun hlsMasterRefreshCanRenewAChildUrlAndStopsWhenRefreshesFail() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8000000
            child.m3u8
        """.trimIndent().encodeToByteArray()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        for (renewUrl in listOf(true, false)) {
            val clock = VirtualClock()
            var masterRequests = 0
            var badSegmentRequests = 0
            val client = fakeClient { _, path ->
                when (path) {
                    "/master.m3u8" -> {
                        masterRequests++
                        200 to master
                    }
                    "/child.m3u8" -> {
                        val segment = if (renewUrl && masterRequests > 1) "renewed.ts" else "expired.ts"
                        val media = """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:2
                            #EXTINF:2.0,
                            $segment
                            #EXT-X-ENDLIST
                        """.trimIndent()
                        200 to media.encodeToByteArray()
                    }
                    "/renewed.ts" -> 200 to ts
                    else -> {
                        badSegmentRequests++
                        403 to ByteArray(0)
                    }
                }
            }
            lateinit var capture: LiveCapture
            var written = 0L
            capture = clock.attach(
                LiveCapture(
                    dir = scratch.newFolder(),
                    request = request("primary", "master.m3u8"),
                    endMs = clock.wallMs + 30_000,
                    client = client,
                    onBytesWritten = {
                        written = it
                        capture.stop()
                    },
                ),
            )
            if (renewUrl) {
                capture.run()
                assertEquals(ts.size.toLong(), written)
                assertEquals(2, masterRequests)
                assertEquals(1, badSegmentRequests)
            } else {
                assertFailsWith<CaptureError> { capture.run() }
                assertEquals(0L, written)
                assertEquals(3, masterRequests)
                assertEquals(3, badSegmentRequests)
            }
        }
    }

    @Test
    fun tsReconnectsToSameFeedAfterShortOutageWithoutBackupsAndKeepsEarlierPart() {
        val clock = VirtualClock()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        var attempts = 0
        val dir = scratch.newFolder()
        lateinit var capture: LiveCapture
        capture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary"),
                endMs = clock.wallMs + 30_000,
                client = fakeClient { _, _ ->
                    attempts++
                    // Healthy, then a ~1.5 s outage (two failed reconnects), then healthy again.
                    if (attempts == 2 || attempts == 3) 503 to ByteArray(0) else 200 to ts
                },
                onBytesWritten = { if (it >= 2L * ts.size) capture.stop() },
            ),
        )

        assertTrue(capture.run().isNotBlank())
        assertEquals(4, attempts)
        assertTrue(ts.contentEquals(dir.resolve("stream.ts").readBytes()))
        assertTrue(ts.contentEquals(dir.resolve("stream-1.ts").readBytes()))
    }

    @Test
    fun tsReconnectStopsOnceOutageBudgetIsSpentAndKeepsCapturedMedia() {
        val clock = VirtualClock()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        var attempts = 0
        val dir = scratch.newFolder()
        val startedVirtualMs = clock.wallMs
        val capture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary"),
                endMs = startedVirtualMs + 60_000,
                client = fakeClient { _, _ ->
                    attempts++
                    if (attempts == 1) 200 to ts else 503 to ByteArray(0)
                },
                reconnectOutageBudgetMs = 1_500L,
            ),
        )

        assertTrue(capture.run().isNotBlank())
        // The old behaviour gave up on the third request; the budget buys at least one more reconnect.
        assertTrue("attempts=$attempts", attempts >= 4)
        assertTrue(clock.wallMs - startedVirtualMs < 30_000)
        assertTrue(ts.contentEquals(dir.resolve("stream.ts").readBytes()))
    }

    @Test
    fun hlsReopensSameOriginAfterOutageWithoutBackupsAndAppendsToPlaylist() {
        val clock = VirtualClock()
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:2
            #EXTINF:2.0,
            playable.ts
            #EXTINF:2.0,
            flaky.ts
            #EXT-X-ENDLIST
        """.trimIndent().encodeToByteArray()
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        var flakyRequests = 0
        var playlistRequests = 0
        val dir = scratch.newFolder()
        lateinit var capture: LiveCapture
        capture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary", "guide.m3u8"),
                endMs = clock.wallMs + 30_000,
                client = fakeClient { _, path ->
                    when (path) {
                        "/guide.m3u8" -> {
                            playlistRequests++
                            200 to playlist
                        }
                        "/playable.ts" -> 200 to ts
                        else -> if (++flakyRequests <= 3) 503 to ByteArray(0) else 200 to ts
                    }
                },
                onBytesWritten = { if (it >= 2L * ts.size) capture.stop() },
            ),
        )

        assertTrue(capture.run().isNotBlank())
        assertEquals(4, flakyRequests)
        assertEquals(2, playlistRequests)
        assertTrue(ts.contentEquals(dir.resolve("index-0.ts").readBytes()))
        assertTrue(ts.contentEquals(dir.resolve("index-1.ts").readBytes()))
        val lines = dir.resolve("index.m3u8").readLines()
        assertEquals(listOf("index-0.ts", "index-1.ts"), lines.filter { it.endsWith(".ts") })
        assertTrue("#EXT-X-DISCONTINUITY" in lines)
    }

    @Test
    fun negativeElapsedClockEnforcesOutageBudgetAndSingleSlowFailureBeforeWindowCloseThrowsNoMedia() {
        val ts = ByteArray(188 * 3).apply { for (index in indices step 188) this[index] = 0x47 }
        var attempts = 0
        val dir = scratch.newFolder()
        val clock = VirtualClock(elapsedMs = -10_000_000L, wallMs = 1_700_000_000_000L)
        val startedVirtualMs = clock.wallMs
        val negativeClockCapture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary"),
                endMs = startedVirtualMs + 60_000,
                client = fakeClient { _, _ ->
                    attempts++
                    if (attempts == 1) 200 to ts else 503 to ByteArray(0)
                },
                reconnectOutageBudgetMs = 800L,
            ),
        )

        assertTrue(negativeClockCapture.run().isNotBlank())
        assertTrue("attempts=$attempts", attempts >= 4)
        assertTrue(clock.wallMs - startedVirtualMs < 15_000)
        assertTrue(ts.contentEquals(dir.resolve("stream.ts").readBytes()))

        // 0-byte capture where < 2 slow attempts fail across endMs must still throw CaptureError(NO_MEDIA).
        var slowAttempts = 0
        var resolvedKey: CaptureMessageKey? = null
        val slowClock = VirtualClock(elapsedMs = -10_000_000L, wallMs = 1_700_000_000_000L)
        val windowEndMs = slowClock.wallMs + 180L
        val zeroByteWindowClose = slowClock.attach(
            LiveCapture(
                dir = scratch.newFolder(),
                request = request("primary"),
                endMs = windowEndMs,
                client = fakeClient { _, _ ->
                    slowAttempts++
                    slowClock.elapsedMs += 240L
                    slowClock.wallMs += 240L
                    503 to ByteArray(0)
                },
                messageResolver = CaptureMessageResolver { key, fallback, _ ->
                    resolvedKey = key
                    fallback
                },
            ),
        )

        val err = assertFailsWith<CaptureError> { zeroByteWindowClose.run() }
        assertEquals(1, slowAttempts)
        assertEquals(RecordingDetailCodes.STREAM_ERROR, err.detailCode)
        assertEquals(CaptureMessageKey.NO_MEDIA, resolvedKey)
    }

    @Test
    fun h15_midRecordingNonTransientHiccupRetriesWithinOutageBudgetWhileZeroByteStillFailsFast() {
        val validTs = ByteArray(188 * 4).also { buf ->
            for (i in 0 until 4) buf[i * 188] = 0x47
        }
        // 1. Mid-recording 403 after valid TS media retries within outage budget and recovers.
        val clock = VirtualClock()
        val dir = scratch.newFolder()
        var attempts = 0
        val capture = clock.attach(
            LiveCapture(
                dir = dir,
                request = request("primary"),
                endMs = clock.wallMs + 30_000L,
                client = fakeClient { _, _ ->
                    attempts++
                    when (attempts) {
                        1 -> 200 to validTs
                        2 -> 403 to "Forbidden".encodeToByteArray()
                        3 -> 200 to validTs
                        else -> {
                            clock.wallMs += 40_000L
                            clock.elapsedMs += 40_000L
                            200 to validTs
                        }
                    }
                },
                reconnectOutageBudgetMs = 60_000L,
            ),
        )
        val detail = capture.run()
        assertTrue("Expected partial detail after mid-recording hiccup, got '$detail'", detail.isNotBlank())
        assertTrue("Expected >= 3 attempts across 403 hiccup, got $attempts", attempts >= 3)
        assertTrue(dir.resolve("stream.ts").length() >= validTs.size)

        // 2. Zero-byte capture receiving HTTP 403 on first attempt still fails fast.
        val zeroClock = VirtualClock()
        var zeroAttempts = 0
        val zeroCapture = zeroClock.attach(
            LiveCapture(
                dir = scratch.newFolder(),
                request = request("primary"),
                endMs = zeroClock.wallMs + 30_000L,
                client = fakeClient { _, _ ->
                    zeroAttempts++
                    403 to "Forbidden".encodeToByteArray()
                },
                reconnectOutageBudgetMs = 60_000L,
            ),
        )
        val failErr = assertFailsWith<CaptureError> { zeroCapture.run() }
        assertEquals(RecordingDetailCodes.STREAM_ERROR, failErr.detailCode)
        assertEquals(1, zeroAttempts)
    }

    private fun request(host: String, path: String = "recording.ts") =
        ResolvedPlaybackRequest("https://$host.example.invalid/$path", "Dialbird test")

    private fun fakeClient(response: (String, String) -> Pair<Int, ByteArray>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val (code, body) = response(url.host, url.encodedPath)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fixture")
                .body(body.toResponseBody())
                .build()
        }.build()
}
