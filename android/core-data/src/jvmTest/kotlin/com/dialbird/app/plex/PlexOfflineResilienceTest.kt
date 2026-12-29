package com.dialbird.app.plex

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path
import okio.Path.Companion.toPath
import okio.Source
import okio.Timeout
import okio.buffer
import okio.fakefilesystem.FakeFileSystem
import org.junit.After
import org.junit.Test
import java.net.ConnectException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlexOfflineResilienceTest {
    private val base = "https://fixture.invalid"
    private val config = PlexConfig(
        enabled = true, serverMachineId = "srv", accountToken = "synthetic", serverAccessToken = "synthetic",
        clientIdentifier = "fixture", wanBaseUrls = listOf(base),
    )
    private val db = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val fs = FakeFileSystem()
    private val paths = CopyOnWriteArrayList<String>()

    private val createdOkClients = CopyOnWriteArrayList<OkHttpClient>()

    @After
    fun close() {
        createdOkClients.forEach { it.closeForTest() }
        createdOkClients.clear()
        db.close()
    }

    private fun client(body: (String) -> String): PlexClient {
        val ok = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            paths += path
            Response.Builder().request(chain.request()).code(200).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body(body(path).toResponseBody()).build()
        }.build().also { createdOkClients += it }
        return PlexClient(IptvHttpClient(ok))
    }

    private fun media(url: String, text: String) =
        HttpBufferedResponse(source = Buffer().writeUtf8(text), code = 200, finalUrl = url, contentLength = text.length.toLong())

    // ---- Offline progress outbox ----

    private suspend fun queue(key: String, positionMs: Long, watched: Boolean) =
        db.plexOfflineProgressOutboxDao().upsert(
            PlexOfflineProgressOutboxEntity(
                plexUserUuid = "", serverMachineId = "srv", ratingKey = key, positionMs = positionMs,
                durationMs = 100_000L, markedWatched = watched, updatedAtEpochMs = 1_000L,
            ),
        )

    private suspend fun flush(client: PlexClient) =
        PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test", { 10_000L })

    @Test
    fun successfulResponseThatIsNotPlexJsonKeepsOfflineProgressPending() = runBlocking {
        queue("42", 20_000L, watched = false)
        for (body in listOf("<html><body>Maintenance</body></html>", "{}", "[]")) {
            assertEquals(0, flush(client { body }), body)
            val row = db.plexOfflineProgressOutboxDao().getPending().filter { it.serverMachineId == "srv" }.single()
            assertEquals("42", row.ratingKey)
            assertEquals(0, row.retryCount)
        }
        // A valid empty container still means the item was deleted.
        assertEquals(1, flush(client { """{"MediaContainer":{"size":0}}""" }))
        assertTrue(db.plexOfflineProgressOutboxDao().getPending().filter { it.serverMachineId == "srv" }.isEmpty())
    }

    @Test
    fun outboxScrobblesOnlyRowsMarkedWatchedWhenTheyWereQueued() = runBlocking {
        val server = client { path ->
            if (path.startsWith("/library/metadata/")) {
                """{"MediaContainer":{"Metadata":[{"ratingKey":"${path.substringAfterLast('/')}","type":"movie","title":"T","viewCount":0}]}}"""
            } else {
                "{}"
            }
        }
        queue("below-threshold", 92_000L, watched = false)
        assertEquals(1, flush(server))
        assertEquals(1, paths.count { it == "/:/timeline" })
        assertEquals(0, paths.count { it == "/:/scrobble" })

        queue("watched", 80_000L, watched = true)
        assertEquals(1, flush(server))
        assertEquals(1, paths.count { it == "/:/scrobble" })
    }

    // ---- Reconnecting during a transfer ----

    private val payload = "0123456789ABCDEFGHIJ"

    /** Delivers ten bytes, then drops the connection. */
    private fun droppingResponse(url: String): HttpBufferedResponse {
        val source = object : Source {
            private var sent = false
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (sent) throw okio.IOException("Connection reset by peer")
                sent = true
                sink.writeUtf8(payload.take(10))
                return 10L
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        return HttpBufferedResponse(
            source = source.buffer(), code = 200, finalUrl = url,
            contentLength = payload.length.toLong(), etagHeader = "\"v1\"",
        )
    }

    private suspend fun downloadThroughOutage(
        dir: Path,
        delays: MutableList<Long>,
        open: (call: Int, url: String) -> HttpBufferedResponse,
    ): VodDownloadEntity {
        fs.createDirectories(dir)
        var calls = 0
        val manager = VodDownloadManager(
            dao = db.vodDownloadDao(), downloadsDir = dir, fileSystem = fs,
            delayFn = { delays += it },
            streamOpener = { url, _, _, _ -> open(++calls, url) },
        )
        manager.enqueue(
            "outage", sourceId = "plex", itemKind = "plex_movie", itemId = "1", title = "Outage",
            streamRef = "$base/library/parts/1/file.mp4",
        )
        return manager.download("outage", ResolvedPlaybackRequest("$base/library/parts/1/file.mp4", "UA"))
    }

    @Test
    fun midDownloadOutageKeepsReconnectingUntilTheServerAnswers() = runBlocking {
        val delays = mutableListOf<Long>()
        val done = downloadThroughOutage("/outage-ok".toPath(), delays) { call, url ->
            when (call) {
                1 -> droppingResponse(url)
                2, 3 -> throw ConnectException("Connection refused")
                else -> HttpBufferedResponse(
                    source = Buffer().writeUtf8(payload.drop(10)), code = 206, finalUrl = url, contentLength = 10L,
                    contentRangeHeader = "bytes 10-19/20", etagHeader = "\"v1\"",
                )
            }
        }
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
        assertEquals(payload, fs.read(done.localPath.toPath()) { readUtf8() })
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
    }

    @Test
    fun midDownloadOutageFailsAfterTheRetryLimitAndKeepsThePartialFile() = runBlocking {
        val delays = mutableListOf<Long>()
        var opens = 0
        val failed = downloadThroughOutage("/outage-fail".toPath(), delays) { call, url ->
            opens = call
            if (call == 1) droppingResponse(url) else throw ConnectException("Connection refused")
        }
        assertEquals(VodDownloadEntity.STATUS_FAILED, failed.status)
        assertEquals(7, opens)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 16_000L), delays)
        assertEquals(payload.take(10), fs.read("${failed.localPath}.part".toPath()) { readUtf8() })
    }

    @Test
    fun firstOpenFailureAndHttpErrorAfterADropStillFailAtOnce() = runBlocking {
        val delays = mutableListOf<Long>()
        val first = downloadThroughOutage("/outage-first".toPath(), delays) { _, _ -> throw ConnectException("Connection refused") }
        assertEquals(VodDownloadEntity.STATUS_FAILED, first.status)
        assertTrue(delays.isEmpty())

        var opens = 0
        val rejected = downloadThroughOutage("/outage-http".toPath(), delays) { call, url ->
            opens = call
            if (call == 1) droppingResponse(url) else throw okio.IOException("HTTP 401")
        }
        assertEquals(VodDownloadEntity.STATUS_FAILED, rejected.status)
        assertEquals(2, opens)
    }

    // ---- Moved downloads directory ----

    private val transcodeItem = PlexMediaItem(ratingKey = "7", key = "/library/metadata/7", type = "movie", title = "Moved")

    private fun transcoder(
        dir: Path,
        open: suspend (String) -> HttpBufferedResponse = { media(it, "SEGMENT0") },
    ) = PlexTranscodeDownloader(
        dao = db.vodDownloadDao(), downloadsDir = dir, plexClient = client { "{}" }, fileSystem = fs,
        textFetcher = { url, _, _ ->
            if ("start.m3u8" in url) "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nindex.m3u8\n"
            else "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
        },
        streamOpener = { url, _, _, _ -> open(url) },
    )

    private suspend fun PlexTranscodeDownloader.queueTranscode(id: String) = enqueue(
        id, item = transcodeItem, mode = PlexDownloadMode.TRANSCODED_720P_4M, baseUrl = base, token = "synthetic",
    )

    private suspend fun PlexTranscodeDownloader.runTranscode(id: String) =
        downloadTranscoded(id, transcodeItem, PlexDownloadMode.TRANSCODED_720P_4M, config, base, PlexRouteTier.WAN)

    @Test
    fun unfinishedDownloadsWithoutAPartFileRestartInTheMovedDirectory() = runBlocking {
        val dir = "/container-new/downloads".toPath().also { fs.createDirectories(it) }
        val manager = VodDownloadManager(
            dao = db.vodDownloadDao(), downloadsDir = dir, fileSystem = fs,
            streamOpener = { url, _, _, _ -> media(url, "ORIGINAL") },
        )
        val request = ResolvedPlaybackRequest("$base/library/parts/1/file.mp4", "UA")
        val original = manager.enqueue(
            "moved_original", sourceId = "plex", itemKind = "plex_movie", itemId = "1", title = "Moved",
            streamRef = request.url,
        )
        val originalName = original.localPath.toPath().name
        db.vodDownloadDao().upsert(
            original.copy(localPath = "/container-old/downloads/$originalName", status = VodDownloadEntity.STATUS_FAILED),
        )
        val doneOriginal = manager.download("moved_original", request)
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, doneOriginal.status)
        assertEquals((dir / originalName).toString(), db.vodDownloadDao().getById("moved_original")?.localPath)
        assertEquals("ORIGINAL", fs.read(dir / originalName) { readUtf8() })

        val transcoder = transcoder(dir)
        val transcode = transcoder.queueTranscode("moved_transcode")
        val transcodeName = transcode.localPath.toPath().name
        db.vodDownloadDao().upsert(
            transcode.copy(localPath = "/container-old/downloads/$transcodeName", status = VodDownloadEntity.STATUS_PAUSED),
        )
        val doneTranscode = transcoder.runTranscode("moved_transcode")
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, doneTranscode.status)
        assertEquals((dir / transcodeName).toString(), db.vodDownloadDao().getById("moved_transcode")?.localPath)

        // Traversal is never rebased, and a completed row with a missing file is not silently restarted.
        db.vodDownloadDao().upsert(
            original.copy(localPath = "/container-old/../escape/$originalName", status = VodDownloadEntity.STATUS_FAILED),
        )
        assertFailsWith<IllegalArgumentException> { manager.download("moved_original", request) }
        db.vodDownloadDao().upsert(
            original.copy(localPath = "/container-old/downloads/gone.mp4", status = VodDownloadEntity.STATUS_COMPLETED),
        )
        assertFailsWith<IllegalArgumentException> { manager.download("moved_original", request) }
        Unit
    }

    // ---- Reconciling beside a live transfer ----

    @Test
    fun reconcileSkipsATranscodeThatAnotherDownloaderIsRunning() = runBlocking {
        val dir = "/reconcile".toPath().also { fs.createDirectories(it) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val foreground = transcoder(dir) { url ->
            entered.complete(Unit)
            release.await()
            media(url, "SEGMENT0")
        }
        foreground.queueTranscode("live")
        val running = async(Dispatchers.Default) { foreground.runTranscode("live") }
        try {
            withTimeout(10_000L) { entered.await() }
            val background = transcoder(dir)
            assertEquals(0, withTimeout(5_000L) { background.reconcileInterruptedDownloads() })
            val status = db.vodDownloadDao().getById("live")?.status
            assertTrue(status == VodDownloadEntity.STATUS_DOWNLOADING || status == VodDownloadEntity.STATUS_QUEUED, "$status")
        } finally {
            release.complete(Unit)
        }
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, withTimeout(10_000L) { running.await() }.status)
    }

    // ---- Turning off a smart rule ----

    private fun episodes(show: String, count: Int) = (1..count).joinToString(
        prefix = """{"MediaContainer":{"Metadata":[""", postfix = "]}}",
    ) { n ->
        """{"ratingKey":"$show-$n","key":"/library/metadata/$show-$n","type":"episode","title":"$show $n",
            "grandparentRatingKey":"$show","parentIndex":1,"index":$n,"viewCount":0,"contentRating":"TV-G",
            "librarySectionTitle":"Shows","Media":[{"id":$n,"container":"mp4","Part":[{"id":$n,
            "key":"/library/parts/$show-$n/file.mp4","container":"mp4","size":8,
            "Stream":[{"id":1,"streamType":1,"codec":"h264"}]}]}]}"""
    }

    private fun checkRuleTurnedOff(turnOff: suspend (PlexDownloadRuleEntity) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("plex-smart-off-").toFile()
        try {
            val stopped = PlexDownloadRuleEntity(
                serverMachineId = "srv", seriesRatingKey = "a", keepNextUnwatchedCount = 3,
                autoDeleteWatchedAndSynced = false, wifiOnly = false, updatedAtEpochMs = 2_000L,
            )
            val other = stopped.copy(seriesRatingKey = "b", updatedAtEpochMs = 1_000L)
            db.plexDownloadRuleDao().upsert(stopped)
            db.plexDownloadRuleDao().upsert(other)
            val entered = CompletableDeferred<Unit>()
            val opened = CopyOnWriteArrayList<String>()
            val downloads = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir.absolutePath.toPath(),
                usableSpaceBytesProvider = { -1L },
                streamOpener = { url, _, _, _ ->
                    opened += url
                    if ("/a-1/" in url) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    media(url, "EPISODE!")
                },
            )
            val smart = PlexSmartDownloadManager(
                db = db,
                plexClient = client { path ->
                    when (path) {
                        "/library/metadata/a/allLeaves" -> episodes("a", 3)
                        "/library/metadata/b/allLeaves" -> episodes("b", 1)
                        else -> """{"MediaContainer":{"size":0}}"""
                    }
                },
                downloadsDir = dir.absolutePath.toPath(),
                vodDownloadManager = downloads,
            )
            val evaluation = async(Dispatchers.Default) { smart.evaluateAndSync(config, base) }
            withTimeout(10_000L) { entered.await() }
            turnOff(stopped)
            val result = withTimeout(10_000L) { evaluation.await() }

            val rows = db.vodDownloadDao().getAll().associateBy { it.itemId }
            assertEquals(VodDownloadEntity.STATUS_PAUSED, assertNotNull(rows["a-1"]).status)
            assertNull(rows["a-2"])
            assertNull(rows["a-3"])
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, assertNotNull(rows["b-1"]).status)
            assertEquals(1, result.enqueuedCount)
            assertTrue(opened.none { "/a-2/" in it || "/a-3/" in it })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deletingASmartRuleStopsItsDownloadsAndLeavesOtherRulesRunning() = checkRuleTurnedOff {
        db.plexDownloadRuleDao().deleteByKey(it.profileId, it.serverMachineId, it.seriesRatingKey)
    }

    @Test
    fun disablingASmartRuleStopsItsDownloadsAndLeavesOtherRulesRunning() = checkRuleTurnedOff {
        db.plexDownloadRuleDao().upsert(it.copy(enabled = false))
    }
}
