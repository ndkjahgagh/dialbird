package com.dialbird.app

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.IntroDbSegmentType
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

class VodDownloadManagerRemediationTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun stagedMediaSurvivesDeathOnEitherSideOfTheRename() = runTest {
        val fs = FakeFileSystem()
        val dir = "/offline".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()
        val manager = VodDownloadManager(dao = dao, downloadsDir = dir, fileSystem = fs)
        val plex = PlexTranscodeDownloader(dao, dir, PlexClient(IptvHttpClient()), fs)
        for (kind in listOf("iptv_movie", VodDownloadManager.CATCHUP, "plex_movie")) {
            val path = dir / "$kind.mp4"
            val staged = VodDownloadEntity(
                downloadId = kind, sourceId = if (kind == "plex_movie") "plex" else "src",
                itemKind = kind, itemId = "1", title = "Movie", streamRef = "", localPath = path.toString(),
                bytesDownloaded = 5L, totalBytes = 5L, posterUrl = "/offline/poster.jpg",
                downloadMode = if (kind == "plex_movie") "TRANSCODED_720P_4M" else "ORIGINAL",
                status = VodDownloadEntity.STATUS_DOWNLOADING, errorDetail = com.dialbird.app.vod.DownloadPromotion.STAGED,
            )
            dao.upsert(staged)
            fs.write(if (kind == VodDownloadManager.CATCHUP) manager.partPathFor(path) else path) { writeUtf8("movie") }
            fs.write(manager.checkpointPathFor(path)) { writeUtf8("stale") }
            if (kind == "plex_movie") plex.reconcileInterruptedDownloads() else manager.reconcileInterruptedDownloads()
            val done = assertNotNull(dao.getById(kind))
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
            assertEquals(staged.posterUrl, done.posterUrl)
            assertEquals("movie", fs.read(path) { readUtf8() })
            assertFalse(fs.exists(manager.checkpointPathFor(path)))
            // The promotion marker alone cannot authenticate a truncated or replaced target.
            dao.upsert(staged.copy(totalBytes = 6L, bytesDownloaded = 6L))
            if (kind == "plex_movie") plex.reconcileInterruptedDownloads() else manager.reconcileInterruptedDownloads()
            assertEquals(VodDownloadEntity.STATUS_PAUSED, dao.getById(kind)?.status)
        }
    }

    @Test
    fun aShortLocalWriteCannotPromoteOrTriggerANetworkRetry() = runTest {
        val fs = FakeFileSystem()
        val dir = "/partial".toPath().also { fs.createDirectories(it) }
        val url = "https://cdn.example.org/video.mp4"
        for (throwAfterWrite in listOf(false, true)) {
            val storage = object : okio.ForwardingFileSystem(fs) {
                override fun sink(file: okio.Path, mustCreate: Boolean): okio.Sink {
                    val sink = super.sink(file, mustCreate)
                    if (!file.name.endsWith(".part")) return sink
                    return object : okio.ForwardingSink(sink) {
                        override fun write(source: Buffer, byteCount: Long) {
                            super.write(source, byteCount - 1)
                            source.skip(1L)
                            if (throwAfterWrite) throw IOException("storage write failed")
                        }
                    }
                }
            }
            var requests = 0
            val manager = VodDownloadManager(
                dao = ThreadSafeVodDownloadDao(), downloadsDir = dir, fileSystem = storage,
                minHostRequestIntervalMs = 0L, streamOpener = { _, _, _, _ ->
                    requests++
                    HttpBufferedResponse(Buffer().writeUtf8("A".repeat(128)), code = 200, finalUrl = url,
                        contentLength = 128L, etagHeader = "\"stable\"")
                },
            )
            val row = manager.enqueue("short-$throwAfterWrite", sourceId = "iptv", itemKind = "iptv_movie", itemId = "1", title = "Movie", streamRef = url)
            val result = manager.download(row.downloadId, ResolvedPlaybackRequest(url, "UA"))
            assertEquals(VodDownloadEntity.STATUS_FAILED, result.status)
            assertFalse(fs.exists(row.localPath.toPath()))
            assertEquals(1, requests)
        }
    }

    @Test
    fun wifiLossAbortsOptionalAttachmentReadAndBlocksTheNextRequest() = runTest {
        val fs = FakeFileSystem()
        val dir = "/wifi".toPath().also { fs.createDirectories(it) }
        val url = "https://cdn.example.org"
        val row = VodDownloadEntity(
            downloadId = "wifi", sourceId = "plex", itemKind = "plex_movie", itemId = "1",
            title = "Movie", streamRef = "", localPath = "/wifi/movie.mp4",
            status = VodDownloadEntity.STATUS_DOWNLOADING,
            subtitleSidecarsJson = """[{"streamId":7,"url":"$url/en.srt"}]""",
        )
        var wifi = true
        var opened = 0
        val (subtitles, poster) = com.dialbird.app.vod.OfflineSidecarFetcher.downloadPlexSidecarsAndPoster(
            downloadId = row.downloadId, entry = row, downloadsDir = dir, fileSystem = fs,
            openStreamFn = { target, _, _, _ ->
                opened++
                val source = object : okio.ForwardingSource(Buffer().writeUtf8("words")) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        wifi = false
                        return super.read(sink, byteCount)
                    }
                }
                HttpBufferedResponse(source.buffer(), 200, target, contentLength = 5L)
            },
            userAgent = "UA", authHeaders = emptyMap(), allowPrivateLan = false,
            trustedOriginUrl = url, posterSourceUrl = "$url/poster.jpg", networkAllowed = { wifi },
        )
        assertEquals(1, opened)
        assertTrue("en.srt" in subtitles)
        assertTrue(poster.isEmpty())
        assertTrue(fs.list(dir).isEmpty())
    }

    @Test
    fun deletingLockedMediaRetainsTheDownloadForRetry() = runTest {
        val fs = FakeFileSystem()
        val dir = "/offline".toPath().also { fs.createDirectories(it) }
        val media = dir / "movie.mp4"
        val dao = ThreadSafeVodDownloadDao()
        var locked = true
        val storage = object : okio.ForwardingFileSystem(fs) {
            override fun delete(path: okio.Path, mustExist: Boolean) {
                if (locked && path == media) throw IOException("File is in use")
                super.delete(path, mustExist)
            }
        }
        val manager = VodDownloadManager(dao = dao, downloadsDir = dir, fileSystem = storage, secretProvider = InMemorySecretStore())
        val entry = VodDownloadEntity(
            downloadId = "locked", profileId = "default", sourceId = "iptv", itemKind = "iptv_movie",
            itemId = "1", title = "Movie", streamRef = "", localPath = media.toString(),
            status = VodDownloadEntity.STATUS_COMPLETED,
        )
        fs.write(media) { writeUtf8("media") }
        dao.upsert(entry)
        assertFalse(manager.cancel(entry.downloadId, deleteRecord = true))
        assertTrue(fs.exists(media))
        assertEquals(entry, dao.getById(entry.downloadId))
        locked = false
        assertTrue(manager.cancel(entry.downloadId, deleteRecord = true))
        assertFalse(fs.exists(media))
        assertNull(dao.getById(entry.downloadId))
        val plex = PlexTranscodeDownloader(dao, dir, PlexClient(IptvHttpClient()), storage)
        fs.write(media) { writeUtf8("transcoded") }
        dao.upsert(entry.copy(sourceId = "plex"))
        locked = true
        assertFalse(plex.cancel(entry.downloadId, deleteRecord = true))
        assertNotNull(dao.getById(entry.downloadId))
        locked = false
        assertTrue(plex.cancel(entry.downloadId, deleteRecord = true))
        assertFalse(fs.exists(media))
        assertNull(dao.getById(entry.downloadId))
    }

    private fun fakePublicDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByName("203.0.113.42"))
    }

    // -------------------------------------------------------------------------
    // P0-13: Fail-closed streamRef sealing, sidecar sanitization, poster & LAN SSRF
    // -------------------------------------------------------------------------

    @Test
    fun p013EnqueueFailsClosedWhenStreamFieldCipherSealFails() = runTest {
        val fs = FakeFileSystem()
        val dir = "/p013_seal".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()
        val secretStore = InMemorySecretStore()
        // Corrupt key (not 32 bytes) must fail CLOSED instead of persisting plaintext streamRef.
        secretStore.setSecrets("src-bad", SourceSecrets(streamStorageKey = "not-a-valid-32-byte-key!!!"))
        secretStore.setSecrets("src-good", SourceSecrets(streamStorageKey = StreamFieldCipher.newKey()))

        val mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            secretProvider = secretStore,
        )

        assertFailsWith<IOException> {
            mgr.enqueue(
                downloadId = "bad_seal",
                sourceId = "src-bad",
                itemKind = "iptv_movie",
                itemId = "m-bad",
                title = "Bad Seal",
                streamRef = "https://cdn.example.com/secret-path/movie.mp4",
            )
        }
        assertNull(dao.getById("bad_seal"), "Failed seal must not persist plaintext row into Room")

        val good = mgr.enqueue(
            downloadId = "good_seal",
            sourceId = "src-good",
            itemKind = "iptv_movie",
            itemId = "m-good",
            title = "Good Seal",
            streamRef = "https://cdn.example.com/secret-path/movie.mp4",
        )
        assertTrue(StreamFieldCipher.isSealed(good.streamRef))
        assertFalse("secret-path" in good.streamRef)
    }

    @Test
    fun p013SanitizeSubtitleSidecarsJsonFailsClosedToEmptyArray() {
        val corruptWithToken = """[{"url":"https://plex.example.com/sub.srt?X-Plex-Token=LEAKED_SECRET"""
        val sanitized = VodDownloadManager.sanitizeSubtitleSidecarsJson(corruptWithToken)
        assertEquals("[]", sanitized)
        assertFalse("LEAKED_SECRET" in sanitized)

        val validWithToken = json.encodeToString(
            listOf(
                PlexExternalSubtitle(
                    streamId = 1L,
                    codec = "srt",
                    url = "https://plex.example.com/library/streams/1?X-Plex-Token=TOP_SECRET&encoding=utf-8",
                ),
            ),
        )
        val clean = VodDownloadManager.sanitizeSubtitleSidecarsJson(validWithToken)
        assertFalse("TOP_SECRET" in clean)
        assertFalse("X-Plex-Token" in clean)
        assertTrue("encoding=utf-8" in clean)
    }

    @Test
    fun p013SidecarFetcherNeverSelfTrustsPosterUrlAndBlocksLanCrossOriginPivot() = runTest {
        val fs = FakeFileSystem()
        val dir = "/p013_sidecars".toPath().also { fs.createDirectories(it) }

        // A) When trustedOriginUrl is null/blank, posterSourceUrl MUST NOT become effectiveTrustedOrigin
        val posterRequests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val dummyEntry = VodDownloadEntity(
            downloadId = "dl_poster_trust",
            profileId = "default",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "1",
            title = "Movie",
            streamRef = "",
            localPath = "/p013_sidecars/movie.mp4",
            status = VodDownloadEntity.STATUS_DOWNLOADING,
            subtitleSidecarsJson = "[]",
        )
        VodDownloadManager.downloadPlexSidecarsAndPoster(
            downloadId = "dl_poster_trust",
            entry = dummyEntry,
            downloadsDir = dir,
            fileSystem = fs,
            openStreamFn = { url, _, headers, _ ->
                posterRequests.add(url to headers)
                HttpBufferedResponse(
                    source = Buffer().writeUtf8("JPEGDATA"),
                    code = 200,
                    finalUrl = url,
                    contentLength = 8L,
                    contentType = "image/jpeg",
                )
            },
            userAgent = "DialbirdTest",
            authHeaders = mapOf("X-Plex-Token" to "header-secret-999"),
            allowPrivateLan = false,
            posterSourceUrl = "https://attacker.example.com/poster.jpg?X-Plex-Token=url-secret-888",
            trustedOriginUrl = null,
        )
        assertEquals(1, posterRequests.size)
        assertFalse("url-secret-888" in posterRequests[0].first)
        assertTrue(posterRequests[0].second.keys.none { it.equals("X-Plex-Token", ignoreCase = true) })

        // B) When allowPrivateLan = true, ALL LAN sidecar/poster fetches MUST strictly match trustedOriginUrl
        val lanRequests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val lanOrigin = "http://192.168.1.50:32400/library/parts/10/file.mkv"
        val sidecarList = listOf(
            PlexExternalSubtitle(streamId = 1L, codec = "srt", url = "http://192.168.1.50:32400/library/streams/1"),
            PlexExternalSubtitle(streamId = 2L, codec = "srt", url = "http://192.168.1.1:80/router-admin.srt"),
            PlexExternalSubtitle(streamId = 3L, codec = "srt", url = "http://192.168.1.50:8080/other-service.srt"),
        )
        val lanEntry = dummyEntry.copy(
            downloadId = "dl_lan_pivot",
            subtitleSidecarsJson = json.encodeToString(sidecarList),
        )
        val (updatedJson, updatedPoster) = VodDownloadManager.downloadPlexSidecarsAndPoster(
            downloadId = "dl_lan_pivot",
            entry = lanEntry,
            downloadsDir = dir,
            fileSystem = fs,
            openStreamFn = { url, _, headers, _ ->
                lanRequests.add(url to headers)
                HttpBufferedResponse(
                    source = Buffer().writeUtf8("SUBDATA"),
                    code = 200,
                    finalUrl = url,
                    contentLength = 7L,
                    contentType = "text/plain",
                )
            },
            userAgent = "DialbirdTest",
            authHeaders = mapOf("X-Plex-Token" to "lan-plex-tok"),
            allowPrivateLan = true,
            posterSourceUrl = "http://10.0.0.1:80/internal-poster.jpg",
            trustedOriginUrl = lanOrigin,
        )
        assertEquals(1, lanRequests.size, "Only strict same-origin LAN subtitle may be fetched: $lanRequests")
        assertTrue(lanRequests[0].first.startsWith("http://192.168.1.50:32400/library/streams/1"))
        assertEquals("lan-plex-tok", lanRequests[0].second["X-Plex-Token"])
        assertEquals("", updatedPoster, "Cross-origin LAN poster must be blocked")
        val savedSubs = json.decodeFromString<List<PlexExternalSubtitle>>(updatedJson)
        assertFalse(savedSubs[0].url.startsWith("http"))
        assertEquals("http://192.168.1.1:80/router-admin.srt", savedSubs[1].url)
        assertEquals("http://192.168.1.50:8080/other-service.srt", savedSubs[2].url)
    }

    // -------------------------------------------------------------------------
    // P1-06: Case-insensitive header & sub-token redaction at L466 and L923
    // -------------------------------------------------------------------------

    @Test
    fun p106RedactsCaseInsensitiveHeadersAndSubTokensOnResolutionAndTransferErrors() = runTest {
        // Direct sub-token redaction check (Bearer & Jellyfin MediaBrowser Token="...")
        val redactedDirect = VodDownloadManager.redactDownloadError(
            rawMessage = "Auth failed for jwt-raw-secret and jf-tok-777 on Dialbird client",
            secrets = SourceSecrets(),
            extraTokens = listOf(
                "Bearer jwt-raw-secret",
                """MediaBrowser Client="Dialbird", Token="jf-tok-777"""",
            ),
        )
        assertFalse("jwt-raw-secret" in redactedDirect)
        assertFalse("jf-tok-777" in redactedDirect)
        assertTrue("Dialbird" in redactedDirect)

        val fs = FakeFileSystem()
        val dir = "/p106_redact".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()

        // 1. Resolution-phase failure (old L466) redacts request headers + posterHeaders case-insensitively
        val resolutionFailMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            authHeadersResolver = {
                throw IOException("Resolve error plex=plex-lower-1 mb=mb-tok-2 bearer=bearer-sub-3 cookie=ck-val-4 poster=poster-tok-5")
            },
        )
        resolutionFailMgr.enqueue(
            downloadId = "dl_res_err",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "1",
            title = "ResErr",
            streamRef = "https://cdn.example.com/movie.mp4",
        )
        val resFailed = resolutionFailMgr.download(
            downloadId = "dl_res_err",
            request = ResolvedPlaybackRequest(
                url = "https://cdn.example.com/movie.mp4",
                userAgent = "UA",
                headers = mapOf(
                    "x-plex-token" to "plex-lower-1",
                    "x-mediabrowser-token" to "mb-tok-2",
                    "authorization" to "Bearer bearer-sub-3",
                    "cookie" to "sid=ck-val-4; theme=dark",
                ),
            ),
            posterHeaders = mapOf("x-plex-token" to "poster-tok-5"),
        )
        assertEquals(VodDownloadEntity.STATUS_FAILED, resFailed.status)
        for (secret in listOf("plex-lower-1", "mb-tok-2", "bearer-sub-3", "ck-val-4", "poster-tok-5")) {
            assertFalse(secret in resFailed.errorDetail, "Resolution errorDetail leaked '$secret': ${resFailed.errorDetail}")
        }

        // 2. Transfer-phase failure (old L923) redacts lowercase headers & sub-tokens
        val transferFailMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { _, _, _, _ ->
                throw IOException("Upstream rejected emby=emby-tok-6 jf=jf-sub-7 cookie=ck-sub-8 poster=poster-sub-9")
            },
        )
        transferFailMgr.enqueue(
            downloadId = "dl_tx_err",
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "2",
            title = "TxErr",
            streamRef = "https://cdn.example.com/movie2.mp4",
        )
        val txFailed = transferFailMgr.download(
            downloadId = "dl_tx_err",
            request = ResolvedPlaybackRequest(
                url = "https://cdn.example.com/movie2.mp4",
                userAgent = "UA",
                headers = mapOf(
                    "x-emby-token" to "emby-tok-6",
                    "authorization" to """MediaBrowser Client="Dialbird", Token="jf-sub-7"""",
                    "cookie" to "auth=ck-sub-8",
                ),
            ),
            posterHeaders = mapOf("x-plex-token" to "poster-sub-9"),
        )
        assertEquals(VodDownloadEntity.STATUS_FAILED, txFailed.status)
        for (secret in listOf("emby-tok-6", "jf-sub-7", "ck-sub-8", "poster-sub-9")) {
            assertFalse(secret in txFailed.errorDetail, "Transfer errorDetail leaked '$secret': ${txFailed.errorDetail}")
        }
    }

    // -------------------------------------------------------------------------
    // P1-37 (VodDownloadManager): Multi-instance control, strict 206, 200 ckpt,
    // enqueue protection, concurrent & sidecar quota
    // -------------------------------------------------------------------------

    @Test
    fun p137MultiInstancePauseCancelAndSanitizedDetachPreemptedTransfer() = runBlocking {
        val fs = FakeFileSystem()
        val dir = "/p137_multi".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()
        val rawId = "dl/multi:unsafe"

        var streamStarted = CompletableDeferred<Unit>()
        var releaseRead = CompletableDeferred<Unit>()
        fun blockingSource(): Source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                streamStarted.complete(Unit)
                runBlocking { releaseRead.await() }
                return -1L
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() {
                releaseRead.complete(Unit)
            }
        }

        val workerMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            ioDispatcher = Dispatchers.IO,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(source = blockingSource().buffer(), code = 200, finalUrl = url, contentLength = 1024L)
            },
        )
        // Separate instance (e.g. foreground UI controller vs background WorkManager worker)
        val uiMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            ioDispatcher = Dispatchers.IO,
            minHostRequestIntervalMs = 0L,
        )

        val enqueued = workerMgr.enqueue(
            downloadId = rawId,
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m-1",
            title = "MultiInstance",
            streamRef = "https://cdn.example.com/multi.mp4",
        )
        val req = ResolvedPlaybackRequest("https://cdn.example.com/multi.mp4", "UA")

        // 1. UI instance pauses transfer running on workerMgr
        val pauseJob = async(Dispatchers.IO) { workerMgr.download(rawId, req) }
        withTimeout(3_000L) { streamStarted.await() }
        uiMgr.pause(rawId)
        withTimeout(3_000L) { pauseJob.join() }
        assertEquals(VodDownloadEntity.STATUS_PAUSED, dao.getById(enqueued.downloadId)?.status)

        // 2. UI instance detaches active response using unsanitized downloadId
        streamStarted = CompletableDeferred()
        releaseRead = CompletableDeferred()
        val detachJob = async(Dispatchers.IO) { workerMgr.download(rawId, req) }
        withTimeout(3_000L) { streamStarted.await() }
        val closeHandle = uiMgr.detachPreemptedTransfer(rawId)
        assertNotNull(closeHandle, "detachPreemptedTransfer must sanitize downloadId and locate cross-instance transfer")
        closeHandle()
        val detachResult = withTimeout(3_000L) { detachJob.await() }
        assertEquals(VodDownloadEntity.STATUS_PAUSED, detachResult.status)

        // 3. UI instance cancels transfer running on workerMgr
        streamStarted = CompletableDeferred()
        releaseRead = CompletableDeferred()
        val cancelJob = async(Dispatchers.IO) { workerMgr.download(rawId, req) }
        withTimeout(3_000L) { streamStarted.await() }
        uiMgr.cancel(rawId, deleteRecord = false)
        withTimeout(3_000L) { cancelJob.join() }
        assertEquals(VodDownloadEntity.STATUS_CANCELLED, dao.getById(enqueued.downloadId)?.status)
        assertFalse(fs.exists(workerMgr.partPathFor(enqueued.localPath.toPath())))
    }

    @Test
    fun overlongRangeCannotLeaveACompletablePartialOnRetry() = runTest {
        val url = "https://cdn.example.org/video.mp4"
        for (length in listOf(20L, -1L)) {
            val fs = FakeFileSystem()
            val dir = "/overflow".toPath().also { fs.createDirectories(it) }
            val requests = mutableListOf<String?>()
            val manager = VodDownloadManager(
                dao = ThreadSafeVodDownloadDao(), downloadsDir = dir, fileSystem = fs,
                minHostRequestIntervalMs = 0L,
                streamOpener = { _, _, headers, _ ->
                    requests.add(headers["Range"])
                    when {
                        requests.size == 1 -> HttpBufferedResponse(
                            source = Buffer().writeUtf8("X".repeat(20)), code = 206, finalUrl = url,
                            contentLength = length, contentRangeHeader = "bytes 0-9/20", etagHeader = "\"media\"",
                        )
                        headers["Range"] != null -> HttpBufferedResponse(
                            source = Buffer(), code = 416, finalUrl = url, contentRangeHeader = "bytes */20",
                            etagHeader = "\"media\"",
                        )
                        else -> HttpBufferedResponse(
                            source = Buffer().writeUtf8("A".repeat(20)), code = 200, finalUrl = url, contentLength = 20L,
                        )
                    }
                },
            )
            val entry = manager.enqueue("overrun", sourceId = "iptv", itemKind = "iptv_movie", itemId = "1", title = "Movie", streamRef = url)
            val request = ResolvedPlaybackRequest(url, "UA")
            assertEquals(VodDownloadEntity.STATUS_FAILED, manager.download(entry.downloadId, request).status)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, manager.resume(entry.downloadId, request).status)
            assertEquals(listOf<String?>(null, null), requests)
            assertEquals("A".repeat(20), fs.read(entry.localPath.toPath()) { readUtf8() })
        }
    }

    @Test
    fun freshPartialResponseCannotCompleteWithoutProofOfTotalMediaLength() = runTest {
        val url = "https://cdn.example.org/video.mp4"
        for (range in listOf("bytes 0-9/*", null, "invalid", "bytes 0-9/10")) {
            val fs = FakeFileSystem()
            val dir = "/fresh".toPath().also { fs.createDirectories(it) }
            val manager = VodDownloadManager(
                dao = ThreadSafeVodDownloadDao(), downloadsDir = dir, fileSystem = fs,
                minHostRequestIntervalMs = 0L,
                streamOpener = { _, _, _, _ ->
                    HttpBufferedResponse(
                        source = Buffer().writeUtf8("0123456789"), code = 206, finalUrl = url,
                        contentLength = 10L, contentRangeHeader = range,
                    )
                },
            )
            val entry = manager.enqueue("fresh", sourceId = "iptv", itemKind = "iptv_movie", itemId = "1", title = "Movie", streamRef = url)
            val result = manager.download(entry.downloadId, ResolvedPlaybackRequest(url, "UA"))
            val complete = range == "bytes 0-9/10"
            assertEquals(if (complete) VodDownloadEntity.STATUS_COMPLETED else VodDownloadEntity.STATUS_FAILED, result.status, range)
            assertEquals(complete, fs.exists(entry.localPath.toPath()), range)
        }
    }

    @Test
    fun p137StrictHttp206RequiresContentRangeAndCheckpointAndHttp200DeletesStaleCkpt() = runTest {
        val fs = FakeFileSystem()
        val dir = "/p137_206".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()
        val fullData = "0123456789ABCDEFGHIJ".encodeToByteArray()

        // A) HTTP 206 with no .ckpt and no Content-Range/ETag MUST restart cleanly from byte 0 (never splice!)
        val unvalidatedRanges = CopyOnWriteArrayList<String?>()
        val unvalMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, headers, _ ->
                val range = headers["Range"]
                unvalidatedRanges.add(range)
                if (range != null) {
                    HttpBufferedResponse(
                        source = Buffer().writeUtf8("CORRUPT_SLICE"),
                        code = 206,
                        finalUrl = url,
                        contentLength = 13L,
                    )
                } else {
                    HttpBufferedResponse(
                        source = Buffer().write(fullData),
                        code = 200,
                        finalUrl = url,
                        contentLength = fullData.size.toLong(),
                    )
                }
            },
        )
        val unvalEntry = unvalMgr.enqueue(
            downloadId = "dl_unval_206",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m1",
            title = "Unval",
            streamRef = "https://cdn.example.com/unval.mp4",
        )
        fs.write(unvalMgr.partPathFor(unvalEntry.localPath.toPath())) { writeUtf8("STALE_10_B") }
        val unvalDone = unvalMgr.download("dl_unval_206", ResolvedPlaybackRequest("https://cdn.example.com/unval.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, unvalDone.status)
        assertEquals(listOf("bytes=10-", null), unvalidatedRanges.toList())
        assertEquals(fullData.decodeToString(), fs.read(unvalDone.localPath.toPath()) { readUtf8() })

        // B) Validated HTTP 206 (matching Content-Range + .ckpt ETag) resumes in 1 request
        val validRanges = CopyOnWriteArrayList<String?>()
        val valMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, headers, _ ->
                validRanges.add(headers["Range"])
                assertEquals("\"v-stable\"", headers["If-Range"])
                val slice = fullData.copyOfRange(10, fullData.size)
                HttpBufferedResponse(
                    source = Buffer().write(slice),
                    code = 206,
                    finalUrl = url,
                    contentLength = slice.size.toLong(),
                    contentRangeHeader = "bytes 10-19/20",
                    etagHeader = "\"v-stable\"",
                )
            },
        )
        val valEntry = valMgr.enqueue(
            downloadId = "dl_val_206",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m2",
            title = "Valid",
            streamRef = "https://cdn.example.com/valid.mp4",
        )
        val valTarget = valEntry.localPath.toPath()
        fs.write(valMgr.partPathFor(valTarget)) { write(fullData, 0, 10) }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            valMgr.checkpointPathFor(valTarget),
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"v-stable\"", totalBytes = 20L),
        )
        val valDone = valMgr.download("dl_val_206", ResolvedPlaybackRequest("https://cdn.example.com/valid.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, valDone.status)
        assertEquals(listOf("bytes=10-"), validRanges.toList())
        assertEquals(fullData.decodeToString(), fs.read(valTarget) { readUtf8() })

        // B2) Matching range geometry alone cannot identify the original representation.
        val noCkptRanges = CopyOnWriteArrayList<String?>()
        val noCkptMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, headers, _ ->
                val range = headers["Range"]
                noCkptRanges.add(range)
                val body = if (range == null) fullData else fullData.copyOfRange(10, fullData.size)
                HttpBufferedResponse(
                    source = Buffer().write(body),
                    code = if (range == null) 200 else 206,
                    finalUrl = url,
                    contentLength = body.size.toLong(),
                    contentRangeHeader = if (range == null) null else "bytes 10-19/20",
                )
            },
        )
        val noCkptEntry = noCkptMgr.enqueue(
            downloadId = "dl_val_206_nockpt",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m2b",
            title = "ValidNoCkpt",
            streamRef = "https://cdn.example.com/valid-nockpt.mp4",
        )
        val noCkptTarget = noCkptEntry.localPath.toPath()
        fs.write(noCkptMgr.partPathFor(noCkptTarget)) { writeUtf8("STALE_10_B") }
        val noCkptDone = noCkptMgr.download("dl_val_206_nockpt", ResolvedPlaybackRequest("https://cdn.example.com/valid-nockpt.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, noCkptDone.status)
        assertEquals(listOf("bytes=10-", null), noCkptRanges.toList())
        assertEquals(fullData.decodeToString(), fs.read(noCkptTarget) { readUtf8() })

        assertFalse(VodDownloadManager.validatePartial206Response(
            resumeFromBytes = 10L,
            contentRangeHeader = "bytes 10-19/20",
            responseEtag = "\"replacement\"",
            responseLastModified = null,
            checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(totalBytes = 20L),
        ))
        assertFalse(VodDownloadManager.validatePartial206Response(
            resumeFromBytes = 10L,
            contentRangeHeader = "bytes 10-19/20",
            responseEtag = "W/\"same\"",
            responseLastModified = null,
            checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "W/\"same\"", totalBytes = 20L),
        ))
        val lastModified = "Wed, 09 Dec 2026 10:00:00 GMT"
        assertFalse(VodDownloadManager.validateComplete416Response(
            existingPartBytes = 20L, probeTotalBytes = 20L, probeEtag = null, probeLastModified = lastModified,
            checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(lastModified = lastModified, totalBytes = 20L),
        ))
        assertFalse(VodDownloadManager.validatePartial206Response(
            resumeFromBytes = 10L,
            contentRangeHeader = "bytes 10-19/20",
            responseEtag = null,
            responseLastModified = lastModified,
            checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(lastModified = lastModified, totalBytes = 20L),
        ))

        // B3) HTTP 206 with persisted .ckpt ETag but missing ETag on 206 response MUST restart from byte 0
        val missingEtagRanges = CopyOnWriteArrayList<String?>()
        val missingEtagMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, headers, _ ->
                val range = headers["Range"]
                missingEtagRanges.add(range)
                if (range != null) {
                    val slice = fullData.copyOfRange(10, fullData.size)
                    HttpBufferedResponse(
                        source = Buffer().write(slice),
                        code = 206,
                        finalUrl = url,
                        contentLength = slice.size.toLong(),
                        contentRangeHeader = "bytes 10-19/20",
                    )
                } else {
                    HttpBufferedResponse(
                        source = Buffer().write(fullData),
                        code = 200,
                        finalUrl = url,
                        contentLength = fullData.size.toLong(),
                    )
                }
            },
        )
        val missingEtagEntry = missingEtagMgr.enqueue(
            downloadId = "dl_missing_etag_206",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m2c",
            title = "MissingEtag",
            streamRef = "https://cdn.example.com/missing-etag.mp4",
        )
        val missingEtagTarget = missingEtagEntry.localPath.toPath()
        fs.write(missingEtagMgr.partPathFor(missingEtagTarget)) { writeUtf8("STALE_10_B") }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            missingEtagMgr.checkpointPathFor(missingEtagTarget),
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"expected-etag\"", totalBytes = 20L),
        )
        val missingEtagDone = missingEtagMgr.download("dl_missing_etag_206", ResolvedPlaybackRequest("https://cdn.example.com/missing-etag.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, missingEtagDone.status)
        assertEquals(listOf("bytes=10-", null), missingEtagRanges.toList())
        assertEquals(fullData.decodeToString(), fs.read(missingEtagTarget) { readUtf8() })

        // C) Non-catchup HTTP 200 restart without validators deletes stale .ckpt before streaming
        var wifiOn = true
        val http200Mgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            isWifiConnected = { wifiOn },
            streamOpener = { url, _, _, _ ->
                var reads = 0
                val src = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return if (reads++ == 0) {
                            sink.writeUtf8("NEWDATA")
                            wifiOn = false
                            7L
                        } else {
                            -1L
                        }
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                HttpBufferedResponse(source = src, code = 200, finalUrl = url, contentLength = -1L)
            },
        )
        val h200Entry = http200Mgr.enqueue(
            downloadId = "dl_h200_ckpt",
            sourceId = "iptv",
            itemKind = "iptv_movie",
            itemId = "m3",
            title = "H200Ckpt",
            streamRef = "https://cdn.example.com/h200.mp4",
        )
        val h200Target = h200Entry.localPath.toPath()
        val h200Ckpt = http200Mgr.checkpointPathFor(h200Target)
        fs.write(http200Mgr.partPathFor(h200Target)) { writeUtf8("OLD_PART") }
        VodDownloadManager.writeDownloadCheckpoint(
            fs,
            h200Ckpt,
            VodDownloadManager.Companion.VodDownloadCheckpoint(etag = "\"stale-etag\"", totalBytes = 999L),
        )
        val h200Paused = http200Mgr.download(
            "dl_h200_ckpt",
            ResolvedPlaybackRequest("https://cdn.example.com/h200.mp4", "UA"),
            wifiOnly = true,
        )
        assertEquals(VodDownloadEntity.STATUS_PAUSED, h200Paused.status)
        assertFalse(fs.exists(h200Ckpt), "Stale .ckpt must be deleted on non-catchup HTTP 200 restart")
    }

    @Test
    fun p137EnqueueProtectsCompletedRowAndQuotaCoversConcurrentAndSidecarBytes() = runBlocking {
        val fs = FakeFileSystem()
        val dir = "/p137_quota".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()

        // A) Completed download is not overwritten back to STATUS_QUEUED by duplicate enqueue()
        val simpleMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(source = Buffer().writeUtf8("COMPLETE_VIDEO"), code = 200, finalUrl = url, contentLength = 14L)
            },
        )
        val e1 = simpleMgr.enqueue("dl_done_guard", sourceId = "iptv", itemKind = "iptv_movie", itemId = "1", title = "Done", streamRef = "https://cdn.example.com/1.mp4")
        val done = simpleMgr.download("dl_done_guard", ResolvedPlaybackRequest("https://cdn.example.com/1.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, done.status)
        val reEnqueued = simpleMgr.enqueue("dl_done_guard", sourceId = "iptv", itemKind = "iptv_movie", itemId = "1", title = "Done", streamRef = "https://cdn.example.com/1.mp4")
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, reEnqueued.status)
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, dao.getById(e1.downloadId)?.status)

        // B) Concurrent downloads share quota enforcement across the directory
        val concFs = SynchronizedFileSystem(FakeFileSystem())
        val dirConcurrent = "/p137_concurrent_quota".toPath().also { concFs.createDirectories(it) }
        val step1Entered = AtomicInteger(0)
        val bothAtSecondChunk = CompletableDeferred<Unit>()
        val concMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dirConcurrent,
            fileSystem = concFs,
            ioDispatcher = Dispatchers.IO,
            defaultMaxStorageBytes = 60L, // Two 20B first chunks fit (40B <= 60B); 25B second chunk exceeds 60B combined
            maxConcurrentPerIptvHost = 2,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                var step = 0
                val src = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return when (step++) {
                            0 -> {
                                sink.write(ByteArray(20) { 0x41 })
                                20L
                            }
                            1 -> {
                                if (step1Entered.incrementAndGet() >= 2) {
                                    bothAtSecondChunk.complete(Unit)
                                }
                                runBlocking {
                                    withTimeout(3_000L) { bothAtSecondChunk.await() }
                                }
                                sink.write(ByteArray(25) { 0x42 })
                                25L
                            }
                            else -> -1L
                        }
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }.buffer()
                HttpBufferedResponse(source = src, code = 200, finalUrl = url, contentLength = -1L)
            },
        )
        concMgr.enqueue("dl_c1", sourceId = "plex", itemKind = "plex_movie", itemId = "c1", title = "C1", streamRef = "https://cdn.example.com/c1.mp4")
        concMgr.enqueue("dl_c2", sourceId = "plex", itemKind = "plex_movie", itemId = "c2", title = "C2", streamRef = "https://cdn.example.com/c2.mp4")
        val j1 = async(Dispatchers.IO) { concMgr.download("dl_c1", ResolvedPlaybackRequest("https://cdn.example.com/c1.mp4", "UA")) }
        val j2 = async(Dispatchers.IO) { concMgr.download("dl_c2", ResolvedPlaybackRequest("https://cdn.example.com/c2.mp4", "UA")) }
        val (r1, r2) = awaitAll(j1, j2)
        assertTrue(
            r1.errorDetail == VodDownloadManager.ERR_QUOTA_EXCEEDED || r2.errorDetail == VodDownloadManager.ERR_QUOTA_EXCEEDED,
            "At least one concurrent download must hit quota when combined bytes exceed 60B: r1=${r1.status}/${r1.errorDetail}, r2=${r2.status}/${r2.errorDetail}",
        )

        // C) Sidecars respect maxStorageBytes remaining quota (use isolated FakeFileSystem since Okio's FakeFileSystem.openFiles is not thread-safe after Part B's concurrent IO)
        val fsSidecar = FakeFileSystem()
        val dirSidecar = "/p137_sidecar_quota".toPath().also { fsSidecar.createDirectories(it) }
        val bigSubPayload = ByteArray(50) { 'S'.code.toByte() }
        val videoPayload = ByteArray(80) { 'V'.code.toByte() }
        val sidecarMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dirSidecar,
            fileSystem = fsSidecar,
            defaultMaxStorageBytes = 90L, // 80B video fits; 50B subtitle exceeds 10B remaining!
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                if ("/library/streams/" in url) {
                    HttpBufferedResponse(source = Buffer().write(bigSubPayload), code = 200, finalUrl = url, contentLength = 50L, contentType = "text/plain")
                } else {
                    HttpBufferedResponse(source = Buffer().write(videoPayload), code = 200, finalUrl = url, contentLength = 80L)
                }
            },
        )
        val subJson = json.encodeToString(
            listOf(PlexExternalSubtitle(streamId = 7L, codec = "srt", url = "https://plex.example.com/library/streams/7")),
        )
        sidecarMgr.enqueue(
            downloadId = "dl_sidecar_quota",
            sourceId = "plex",
            itemKind = "plex_movie",
            itemId = "7",
            title = "QuotaSub",
            streamRef = "https://plex.example.com/library/parts/7/file.mp4",
            subtitleSidecarsJson = subJson,
        )
        val sidecarDone = sidecarMgr.download(
            "dl_sidecar_quota",
            ResolvedPlaybackRequest("https://plex.example.com/library/parts/7/file.mp4", "UA"),
        )
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, sidecarDone.status, "sidecarDone.errorDetail=${sidecarDone.errorDetail}")
        assertTrue(VodDownloadManager.usedStorageBytes(fsSidecar, dirSidecar) <= 90L)
        val persistedSubs = json.decodeFromString<List<PlexExternalSubtitle>>(sidecarDone.subtitleSidecarsJson)
        assertTrue(persistedSubs.single().url.startsWith("https://"), "Oversized sidecar must not be written past quota")
    }

    // -------------------------------------------------------------------------
    // P1-37 + P2-38 (IptvVodRepository): detailCache kind, M3U coalescing & key,
    // backup-DNS cookie isolation, case-insensitive headers, Stalker sig & cache
    // -------------------------------------------------------------------------

    @Test
    fun p137IptvVodRepositoryDetailKeyM3uCoalescingBackupDnsCookieAndStalkerSig() = runBlocking {
        // 1. Xtream detailCache distinguishes MOVIE vs SERIES with identical item.id
        val detailHits = CopyOnWriteArrayList<String>()
        val xtOkClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                detailHits.add(url)
                val body = when {
                    "action=get_vod_info" in url -> """{"info":{"plot":"Movie Plot","movie_image":"","rating":"8.0"}}"""
                    "action=get_series_info" in url -> """{"info":{"plot":"Series Plot"},"episodes":{"1":[{"id":"e1","episode_num":"1","title":"Pilot","container_extension":"mp4"}]}}"""
                    else -> "{}"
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
        val xtRepo = IptvVodRepository(httpClient = IptvHttpClient(xtOkClient))
        val xtSource = PlaylistSourceEntity(id = "xt1", name = "Xt", sourceType = SourceType.XTREAM.name, classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name)
        val xtSecrets = SourceSecrets(xtreamBaseUrl = "https://xt.example.com", xtreamUsername = "u", xtreamPassword = "p")
        val movieItem = VodCatalogItem(
            id = "100",
            sourceId = "xt1",
            kind = VodKind.MOVIE,
            title = "SameIdMovie",
            categoryId = "cat-1",
            categoryName = "Action",
            providerItemId = "100",
        )
        val seriesItem = VodCatalogItem(
            id = "100",
            sourceId = "xt1",
            kind = VodKind.SERIES,
            title = "SameIdSeries",
            categoryId = "cat-1",
            categoryName = "Action",
            providerItemId = "100",
        )

        val mDetail = xtRepo.getDetailAsync(xtSource, xtSecrets, movieItem, "UA")
        val sDetail = xtRepo.getDetailAsync(xtSource, xtSecrets, seriesItem, "UA")
        assertEquals("Movie Plot", mDetail.plot)
        assertEquals("Series Plot", sDetail.plot)
        assertEquals(1, sDetail.seasons[1]?.size)
        assertEquals(2, detailHits.size)

        // 2. M3U concurrent Movies + Series coalesces into 1 HTTP fetch, and playlistUrl/UA changes invalidate cache
        val m3uFetches = AtomicInteger(0)
        val fetchEntered = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val m3uBody = """
            #EXTM3U
            #EXTINF:-1 group-title="Movies",Matrix (1999)
            https://cdn.example.com/movies/matrix.mp4
            #EXTINF:-1 group-title="Series",Silo S01E01
            https://cdn.example.com/series/silo_s01e01.mp4
        """.trimIndent()
        val m3uOkClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val n = m3uFetches.incrementAndGet()
                if (n == 1) {
                    fetchEntered.complete(Unit)
                    runBlocking { withTimeout(3_000L) { releaseFetch.await() } }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(m3uBody.toResponseBody("audio/x-mpegurl".toMediaType()))
                    .build()
            }
            .build()
        try {
            val m3uRepo = IptvVodRepository(httpClient = IptvHttpClient(m3uOkClient))
            val m3uSource = PlaylistSourceEntity(id = "m3u1", name = "M3U", sourceType = SourceType.M3U_PLAYLIST.name, classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name)
            val m3uSecretsA = SourceSecrets(playlistUrl = "https://cdn.example.com/v1.m3u")
            val (movCats, serCats) = coroutineScope {
                val d1 = async(Dispatchers.IO) { m3uRepo.getCategoriesAsync(m3uSource, m3uSecretsA, VodKind.MOVIE, "UA-1") }
                withTimeout(3_000L) { fetchEntered.await() }
                // UNDISPATCHED enters getCategoriesAsync synchronously up to the in-flight M3U lock while d1 is mid-flight.
                val d2 = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    m3uRepo.getCategoriesAsync(m3uSource, m3uSecretsA, VodKind.SERIES, "UA-1")
                }
                assertFalse(d2.isCompleted, "d2 must wait on in-flight M3U fetch rather than hitting a populated cache")
                releaseFetch.complete(Unit)
                d1.await() to d2.await()
            }
            assertEquals(1, m3uFetches.get(), "Concurrent Movies + Series M3U loads must coalesce")
            assertEquals(listOf("Movies"), movCats.map { it.name })
            assertEquals(listOf("Series"), serCats.map { it.name })
            // Changing playlistUrl invalidates cache
            m3uRepo.getCategoriesAsync(m3uSource, SourceSecrets(playlistUrl = "https://cdn.example.com/v2.m3u"), VodKind.MOVIE, "UA-1")
            assertEquals(2, m3uFetches.get())
            // Changing userAgent invalidates cache
            m3uRepo.getCategoriesAsync(m3uSource, SourceSecrets(playlistUrl = "https://cdn.example.com/v2.m3u"), VodKind.MOVIE, "UA-2")
            assertEquals(3, m3uFetches.get())
        } finally {
            releaseFetch.complete(Unit)
            m3uOkClient.closeForTest()
            xtOkClient.closeForTest()
        }

        // 3. Backup DNS strips per-entry Cookie & merges headers case-insensitively without duplicates
        val cookieHeadersRef = StoredStreamHeaders.encode(
            mapOf("Cookie" to "sid=primary-only", "Origin" to "https://old-origin.example.com"),
        )
        val vodSecrets = SourceSecrets(
            xtreamBaseUrl = "https://primary.example.com",
            xtreamBackupBaseUrl = "https://backup.example.com",
            xtreamUsername = "u",
            xtreamPassword = "p",
            exportHeaderName = "origin",
            exportHeaderValue = "https://custom-origin.example.com",
        )
        val vodItem = VodCatalogItem(
            id = "v1",
            sourceId = "xt1",
            kind = VodKind.MOVIE,
            title = "BackupCookieTest",
            categoryId = "cat-1",
            categoryName = "Action",
            streamRef = "xtream:vod:10.mp4",
            streamHeadersRef = cookieHeadersRef,
        )
        val primaryReq = xtRepo.resolvePlaybackAtDnsIndex(xtSource, vodSecrets, vodItem, globalDefaultUserAgent = "UA", backupDnsIndex = 0)
        assertEquals("sid=primary-only", primaryReq.headers["Cookie"])
        assertEquals(1, primaryReq.headers.keys.count { it.equals("Origin", ignoreCase = true) })
        assertEquals("https://custom-origin.example.com", primaryReq.headers["origin"])

        val backupReq = xtRepo.resolvePlaybackAtDnsIndex(xtSource, vodSecrets, vodItem, globalDefaultUserAgent = "UA", backupDnsIndex = 1)
        assertTrue(backupReq.url.startsWith("https://backup.example.com/"))
        assertTrue(backupReq.headers.keys.none { it.equals("Cookie", ignoreCase = true) }, "Per-entry Cookie must not leak to backup DNS origin")
        assertEquals(1, backupReq.headers.keys.count { it.equals("Origin", ignoreCase = true) })
        assertEquals("https://custom-origin.example.com", backupReq.headers["origin"])

        // 4. Stalker caches once across MOVIE/SERIES & hashes password in stalkerPortals signature
        val stalkerPageCalls = AtomicInteger(0)
        val stalkerOkClient = IptvHttpClient.createGuardedClient(upstreamDns = fakePublicDns(), defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = when {
                    "action=handshake" in url -> """{"js":{"token":"st-tok-1"}}"""
                    "action=get_profile" in url -> """{"js":{"id":"1"}}"""
                    "action=get_categories" in url -> """{"js":[{"id":"movies","title":"Movies","censored":"1"}]}"""
                    "action=get_ordered_list" in url -> {
                        stalkerPageCalls.incrementAndGet()
                        """{"js":{"total_items":"1","max_page_items":"14","data":[{"id":"55","name":"Stalker Movie","cmd":"/media/55.mpg","is_series":"0"}]}}"""
                    }
                    else -> """{"js":true}"""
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
        try {
            val stalkerRepo = IptvVodRepository(httpClient = IptvHttpClient(stalkerOkClient))
            val stalkerSource = PlaylistSourceEntity(id = "st1", name = "Stalker", sourceType = SourceType.STALKER.name, classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name)
            val stalkerSecrets = SourceSecrets(
                portalUrl = "https://portal.example.com/c/",
                portalMac = "00:1A:79:11:22:33",
                portalUser = "user1",
                portalPassword = "SUPER_SECRET_STALKER_PASS",
            )
            stalkerRepo.getItemsAsync(stalkerSource, stalkerSecrets, VodKind.MOVIE, "*", "All", page = 1, globalDefaultUserAgent = "UA")
            stalkerRepo.getItemsAsync(stalkerSource, stalkerSecrets, VodKind.SERIES, "*", "All", page = 1, globalDefaultUserAgent = "UA")
            assertEquals(1, stalkerPageCalls.get(), "Stalker unified VOD page must not double-cache across MOVIE and SERIES")
            val sig = stalkerRepo.stalkerPortalSignatureForTest("st1")
            assertNotNull(sig)
            assertFalse("SUPER_SECRET_STALKER_PASS" in sig, "Stalker portal cache signature must not retain plaintext password")
            assertEquals(64, sig.length)
        } finally {
            stalkerOkClient.closeForTest()
        }
    }

    // -------------------------------------------------------------------------
    // P2-37: Jellyfin remembered fallback, 416 byte-0 skip, bounded throttles,
    // robust status parser, VodMetadataEnricher & IntroDbClient
    // -------------------------------------------------------------------------

    @Test
    fun p237JellyfinFallbackRememberedAcrossChunksSkip416AtByte0BoundedThrottlesAndStatusParser() = runTest {
        val fs = FakeFileSystem()
        val dir = "/p237_vod".toPath().also { fs.createDirectories(it) }
        val dao = ThreadSafeVodDownloadDao()

        // 1. Jellyfin /Download -> /Stream fallback is remembered across range chunks (only 1 failed /Download probe)
        val downloadEndpointHits = AtomicInteger(0)
        val streamEndpointHits = AtomicInteger(0)
        val fullPayload = "AAAAAAAAAA_BBBBBBBBBB_CCCCCCCCCC".encodeToByteArray() // 32 bytes
        val jfMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, headers, _ ->
                if ("/Items/jf-1/Download" in url) {
                    downloadEndpointHits.incrementAndGet()
                    HttpBufferedResponse(source = Buffer(), code = 404, finalUrl = url)
                } else {
                    streamEndpointHits.incrementAndGet()
                    val start = headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                    val endExclusive = minOf(start + 11, fullPayload.size)
                    val slice = fullPayload.copyOfRange(start, endExclusive)
                    HttpBufferedResponse(
                        source = Buffer().write(slice),
                        code = 206,
                        finalUrl = url,
                        contentLength = slice.size.toLong(),
                        contentRangeHeader = "bytes $start-${endExclusive - 1}/${fullPayload.size}",
                        etagHeader = "\"jf-chunked\"",
                    )
                }
            },
        )
        jfMgr.enqueue(
            downloadId = "dl_jf_chunks",
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "jf-1",
            title = "ChunkedJf",
            streamRef = "https://jf.example.com/Items/jf-1/Download",
        )
        val jfDone = jfMgr.download(
            "dl_jf_chunks",
            ResolvedPlaybackRequest("https://jf.example.com/Items/jf-1/Download", "UA"),
        )
        assertEquals(VodDownloadEntity.STATUS_COMPLETED, jfDone.status)
        assertEquals(1, downloadEndpointHits.get(), "Failed Jellyfin /Download must not repeat on subsequent range chunks")
        assertEquals(3, streamEndpointHits.get())
        assertEquals(fullPayload.decodeToString(), fs.read(jfDone.localPath.toPath()) { readUtf8() })

        // 2. Skip 416 probe at byte 0
        val byte0Calls = AtomicInteger(0)
        val mgr416 = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                byte0Calls.incrementAndGet()
                HttpBufferedResponse(source = Buffer(), code = 416, finalUrl = url)
            },
        )
        mgr416.enqueue("dl_416_zero", sourceId = "iptv", itemKind = "iptv_movie", itemId = "z0", title = "Z0", streamRef = "https://cdn.example.com/z0.mp4")
        val z0Res = mgr416.download("dl_416_zero", ResolvedPlaybackRequest("https://cdn.example.com/z0.mp4", "UA"))
        assertEquals(VodDownloadEntity.STATUS_FAILED, z0Res.status)
        assertEquals(1, byte0Calls.get(), "416 at byte 0 must fail immediately without probing or restarting")

        // 3. Bounded hostThrottles map (<= 64 across 80 distinct hosts)
        val throttleMgr = VodDownloadManager(
            dao = dao,
            downloadsDir = dir,
            fileSystem = fs,
            minHostRequestIntervalMs = 0L,
            streamOpener = { url, _, _, _ ->
                HttpBufferedResponse(source = Buffer().writeUtf8("OK"), code = 200, finalUrl = url, contentLength = 2L)
            },
        )
        for (i in 1..80) {
            val url = "https://host-$i.example.com/m.mp4"
            throttleMgr.enqueue("dl_h_$i", sourceId = "iptv", itemKind = "iptv_movie", itemId = "h$i", title = "H$i", streamRef = url)
            throttleMgr.download("dl_h_$i", ResolvedPlaybackRequest(url, "UA"))
        }
        assertTrue(throttleMgr.hostThrottleCountForTest() <= 64, "hostThrottles must stay bounded (got ${throttleMgr.hostThrottleCountForTest()})")

        // 4. Robust HTTP status parser
        assertEquals(429, VodDownloadManager.extractHttpStatusCode(IOException("HTTP 429")))
        assertEquals(503, VodDownloadManager.extractHttpStatusCode(IOException("HTTP/1.1 503 Service Unavailable")))
        assertEquals(416, VodDownloadManager.extractHttpStatusCode(IOException("HTTP/2 416")))
        assertEquals(404, VodDownloadManager.extractHttpStatusCode(IOException("Upstream failed: HTTP status 404")))
        assertNull(VodDownloadManager.extractHttpStatusCode(IOException("Failed reading http://example.com/file 404")))
        assertNull(VodDownloadManager.extractHttpStatusCode(IOException("HTTP 999")))
        assertNull(VodDownloadManager.extractHttpStatusCode(IOException("HTTP 4040")))
    }

    @Test
    fun p237VodMetadataEnricherTransientFailuresCrlfBareYearAndIdempotency() = runTest {
        // 1. Bare-year title preservation & idempotency
        assertEquals("1917" to "", VodMetadataEnricher.extractTitleAndYear("1917"))
        assertEquals("Blade Runner 2049" to "", VodMetadataEnricher.extractTitleAndYear("Blade Runner 2049"))
        assertEquals("Blade Runner 2049" to "", VodMetadataEnricher.extractTitleAndYear("Blade Runner 2049 4K"))
        assertEquals("2001: A Space Odyssey" to "", VodMetadataEnricher.extractTitleAndYear("2001: A Space Odyssey"))
        assertEquals("1917" to "2019", VodMetadataEnricher.extractTitleAndYear("1917 (2019) [4K]"))
        assertEquals("The Matrix" to "1999", VodMetadataEnricher.extractTitleAndYear("The.Matrix.1999.2160p.UHD.BluRay.REMUX.HEVC.Atmos"))

        val idempotentSamples = listOf(
            "EN - 4K - Blade Runner 2049 (2017) [UHD HDR10+]",
            "[US] EN: Dune: Part Two (2024) [4K] [Atmos] [Remastered] [IMAX]",
            "1917",
            "Blade Runner 2049",
            "The.Matrix.1999.1080p.BluRay.x264",
        )
        for (sample in idempotentSamples) {
            val once = VodMetadataEnricher.cleanSearchTitle(sample)
            val twice = VodMetadataEnricher.cleanSearchTitle(once)
            assertEquals(once, twice, "cleanSearchTitle must be idempotent for '$sample'")
        }

        // 2. Transient fallback 503 does not poison 24h negative cache; credits 503 does not lock 30d empty cast; CRLF sanitized
        val cacheDao = InMemoryVodMetadataCacheDao()
        val nowSec = AtomicLong(1_700_000_000L)
        var failFallback = true
        var failCredits = true
        val seenAuthHeaders = CopyOnWriteArrayList<String>()
        val enricher = VodMetadataEnricher(
            cacheDao = cacheDao,
            nowEpochSec = { nowSec.get() },
            tmdbConfigProvider = { TmdbConfig(enabled = true, apiReadAccessToken = "tok-clean\r\nX-Injected: evil") },
            rawExecutor = { spec ->
                seenAuthHeaders.add(spec.headers["Authorization"].orEmpty())
                when {
                    "/search/movie" in spec.url && "&year=" in spec.url ->
                        HttpRawResponse(200, spec.url, ByteArray(0), """{"results":[]}""")
                    "/search/movie" in spec.url ->
                        if (failFallback) {
                            HttpRawResponse(503, spec.url, ByteArray(0), "Service Unavailable")
                        } else {
                            HttpRawResponse(
                                200,
                                spec.url,
                                ByteArray(0),
                                """{"results":[{"id":42,"title":"1917","release_date":"2019-12-25","overview":"War","vote_average":8.1,"genre_ids":[10752]}]}""",
                            )
                        }
                    "/credits" in spec.url ->
                        if (failCredits) {
                            HttpRawResponse(503, spec.url, ByteArray(0), "Temporary credits outage")
                        } else {
                            HttpRawResponse(
                                200,
                                spec.url,
                                ByteArray(0),
                                """{"cast":[{"name":"George MacKay","order":0}],"crew":[{"name":"Sam Mendes","job":"Director"}]}""",
                            )
                        }
                    else -> HttpRawResponse(404, spec.url, ByteArray(0), "{}")
                }
            },
        )

        // Fallback 503 -> returns null AND does NOT insert negative cache entry
        assertNull(enricher.enrichOrGetCached(VodKind.MOVIE, "1917", "2018"))
        assertNull(cacheDao.getByKey(VodMetadataEnricher.buildCacheKey(VodKind.MOVIE, "1917", "2018")))

        // Retry with fallback working but credits 503 -> returns metadata WITHOUT 30d caching empty credits
        failFallback = false
        val partial = enricher.enrichOrGetCached(VodKind.MOVIE, "1917", "2018")
        assertNotNull(partial)
        assertEquals(42, partial.tmdbId)
        assertTrue(VodMetadataEnricher.castNames(partial).isEmpty())
        assertNull(cacheDao.getByKey(VodMetadataEnricher.buildCacheKey(VodKind.MOVIE, "1917", "2018")))

        // Retry once credits recover -> caches complete entry with cast & director
        failCredits = false
        val complete = enricher.enrichOrGetCached(VodKind.MOVIE, "1917", "2018")
        assertNotNull(complete)
        assertEquals(listOf("George MacKay"), VodMetadataEnricher.castNames(complete))
        assertEquals(listOf("Sam Mendes"), VodMetadataEnricher.directorNames(complete))
        assertNotNull(cacheDao.getByKey(VodMetadataEnricher.buildCacheKey(VodKind.MOVIE, "1917", "2018")))

        // Every Authorization header had CR/LF stripped
        assertTrue(seenAuthHeaders.isNotEmpty())
        assertTrue(seenAuthHeaders.all { it.startsWith("Bearer tok-clean") && '\r' !in it && '\n' !in it })
    }

    @Test
    fun p237IntroDbClientEmptyCacheTtlAndRejectsNonFiniteConfidence() = runTest {
        // 1. Reject NaN / Infinity confidence before serialization
        val parsed = IntroDbClient.parseSegmentsResponse(
            """
            [
              {"type":"intro","start_ms":1000,"end_ms":5000,"confidence":0.95},
              {"type":"outro","start_ms":10000,"end_ms":20000,"confidence":NaN},
              {"type":"recap","start_ms":20000,"end_ms":25000,"confidence":"Infinity"}
            ]
            """.trimIndent(),
        )
        assertEquals(1, parsed.size)
        assertEquals(IntroDbSegmentType.INTRO, parsed.single().type)
        // Must serialize cleanly without throwing special-float exception
        val encoded = json.encodeToString(parsed)
        assertTrue("0.95" in encoded)

        assertFailsWith<IllegalArgumentException> {
            IntroDbSegment(IntroDbSegmentType.INTRO, 0L, 1000L, confidence = Double.NaN)
        }
        assertFailsWith<IllegalArgumentException> {
            IntroDbSegment(IntroDbSegmentType.INTRO, 0L, 1000L, confidence = Double.POSITIVE_INFINITY)
        }

        // 2. Empty cache expires after EMPTY_CACHE_TTL_MS instead of caching permanently
        val clockMs = AtomicLong(1_000_000L)
        val calls = AtomicInteger(0)
        var returnEmpty = true
        val client = IntroDbClient(
            enabledProvider = { true },
            isOnlineProvider = { true },
            nowMs = { clockMs.get() },
            rawExecutor = { spec ->
                calls.incrementAndGet()
                val body = if (returnEmpty) "[]" else """[{"type":"intro","start_ms":5000,"end_ms":30000}]"""
                HttpRawResponse(200, spec.url, ByteArray(0), body)
            },
        )
        assertTrue(client.fetchSegments(imdbId = "tt1234567", season = 1, episode = 1).isEmpty())
        assertEquals(1, calls.get())
        // Within empty TTL -> cached
        clockMs.addAndGet(60_000L)
        assertTrue(client.fetchSegments(imdbId = "tt1234567", season = 1, episode = 1).isEmpty())
        assertEquals(1, calls.get())
        // Past EMPTY_CACHE_TTL_MS -> re-fetches and sees newly published segments
        returnEmpty = false
        clockMs.addAndGet(IntroDbClient.EMPTY_CACHE_TTL_MS)
        val fresh = client.fetchSegments(imdbId = "tt1234567", season = 1, episode = 1)
        assertEquals(1, fresh.size)
        assertEquals(2, calls.get())
    }

    // -------------------------------------------------------------------------
    // P2-38: ConcurrentDownloadCoordinator child-coroutine reentrancy & metadata fail-closed
    // -------------------------------------------------------------------------

    @Test
    fun p238ConcurrentDownloadCoordinatorChildReentrancyAndMetadataEncodeFailClosed(): Unit = runBlocking {
        // 1. Concurrent async children inside withClaim MUST serialize (no child reentrancy bypass!)
        val activeInChildren = AtomicInteger(0)
        val maxConcurrentChildren = AtomicInteger(0)
        ConcurrentDownloadCoordinator.withClaim("/p238|child_key") {
            // Same-coroutine & withContext(Dispatchers.IO) nesting must still work cleanly without deadlock
            withContext(Dispatchers.IO) {
                ConcurrentDownloadCoordinator.withClaim("/p238|child_key") {
                    assertEquals(0, activeInChildren.get())
                }
            }
            coroutineScope {
                val release = CompletableDeferred<Unit>()
                val c1 = async(start = CoroutineStart.UNDISPATCHED) {
                    ConcurrentDownloadCoordinator.withClaim("/p238|child_key") {
                        val c = activeInChildren.incrementAndGet()
                        maxConcurrentChildren.updateAndGet { prev -> maxOf(prev, c) }
                        try {
                            release.await()
                        } finally {
                            activeInChildren.decrementAndGet()
                        }
                    }
                }
                val c2 = async(start = CoroutineStart.UNDISPATCHED) {
                    ConcurrentDownloadCoordinator.withClaim("/p238|child_key") {
                        val c = activeInChildren.incrementAndGet()
                        maxConcurrentChildren.updateAndGet { prev -> maxOf(prev, c) }
                        activeInChildren.decrementAndGet()
                    }
                }
                try {
                    assertFalse(c2.isCompleted, "Second sibling must wait for the first sibling's release")
                    assertEquals(1, activeInChildren.get())
                } finally {
                    release.complete(Unit)
                }
                awaitAll(c1, c2)
            }
        }
        assertEquals(1, maxConcurrentChildren.get(), "Sibling child coroutines inside withClaim must not execute concurrently")

        // 2. Escaped ClaimedKeysContext reused after outer withClaim exits CANNOT bypass mutex
        var capturedCtx: CoroutineContext? = null
        ConcurrentDownloadCoordinator.withClaim("/p238|escaped_key") {
            capturedCtx = currentCoroutineContext().minusKey(Job)
        }
        val activeEscaped = AtomicInteger(0)
        val maxEscaped = AtomicInteger(0)
        val e1Entered = CompletableDeferred<Unit>()
        val releaseE1 = CompletableDeferred<Unit>()
        val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val e1 = externalScope.async(capturedCtx!!) {
                ConcurrentDownloadCoordinator.withClaim("/p238|escaped_key") {
                    val c = activeEscaped.incrementAndGet()
                    maxEscaped.updateAndGet { prev -> maxOf(prev, c) }
                    e1Entered.complete(Unit)
                    try {
                        withTimeout(3_000L) { releaseE1.await() }
                    } finally {
                        activeEscaped.decrementAndGet()
                    }
                }
            }
            withTimeout(3_000L) { e1Entered.await() }
            // UNDISPATCHED synchronously attempts to acquire the same claim while e1 holds it.
            val e2 = externalScope.async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                ConcurrentDownloadCoordinator.withClaim("/p238|escaped_key") {
                    val c = activeEscaped.incrementAndGet()
                    maxEscaped.updateAndGet { prev -> maxOf(prev, c) }
                    activeEscaped.decrementAndGet()
                }
            }
            assertFalse(e2.isCompleted, "e2 must wait while e1 holds the claim with an expired ClaimedKeysContext")
            assertEquals(1, activeEscaped.get())
            releaseE1.complete(Unit)
            awaitAll(e1, e2)
            assertEquals(1, maxEscaped.get(), "Expired ClaimedKeysContext must not bypass ConcurrentDownloadCoordinator")
        } finally {
            releaseE1.complete(Unit)
            externalScope.cancel()
        }

        // 3. OfflineDownloadMetadataCodec does NOT silently wipe metadata to "[]" on encode error
        assertFailsWith<IllegalStateException> {
            OfflineDownloadMetadataCodec.encodeWithSerializer(
                contentRating = "TV-MA",
                ratingKnown = true,
                serverIdentity = "srv-1",
                serializer = { throw IllegalStateException("Simulated encode failure") },
            )
        }
        Unit
    }

    @Test
    fun resolveImdbIdRetriesARecordedMissOnlyAfterItExpires() = runTest {
        var nowSec = 1_700_000_000L
        var published = false
        val tmdbUrls = CopyOnWriteArrayList<String>()
        val enricher = VodMetadataEnricher(
            cacheDao = InMemoryVodMetadataCacheDao(),
            nowEpochSec = { nowSec },
            tmdbConfigProvider = { TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-tok") },
            rawExecutor = { spec ->
                tmdbUrls.add(spec.url)
                val body = when {
                    "/search/tv" in spec.url ->
                        if (published) """{"results":[{"id":100,"name":"Dark","first_air_date":"2017-12-01"}]}""" else """{"results":[]}"""
                    "/credits" in spec.url -> """{"cast":[],"crew":[]}"""
                    spec.url.endsWith("/tv/100/external_ids") -> """{"imdb_id":"tt5753856"}"""
                    else -> error("Unexpected request ${spec.url}")
                }
                HttpRawResponse(200, spec.url, ByteArray(0), body)
            },
        )
        suspend fun resolve() = enricher.resolveImdbId(VodKind.SERIES, "Dark", "2017", explicitTmdbId = null)

        assertNull(resolve())
        val requestsForMiss = tmdbUrls.size
        published = true
        nowSec += 23L * 3600L
        assertNull(resolve())
        assertEquals(requestsForMiss, tmdbUrls.size)
        nowSec += 2L * 3600L
        assertEquals("tt5753856", resolve())
    }

    @Test
    fun m123_resolveImdbIdAndIntroDbMovieVsEpisodeRequests() = runTest {
        val cacheDao = InMemoryVodMetadataCacheDao()
        val seriesKey = VodMetadataEnricher.buildCacheKey(VodKind.SERIES, "Dark", "2017")
        cacheDao.upsert(
            VodMetadataCacheEntity(
                cacheKey = seriesKey,
                tmdbId = 100,
                title = "Dark",
                year = "2017",
                fetchedAtEpochSec = 1_700_000_000L,
            ),
        )
        val tmdbUrls = CopyOnWriteArrayList<String>()
        val enricher = VodMetadataEnricher(
            cacheDao = cacheDao,
            nowEpochSec = { 1_700_000_100L },
            tmdbConfigProvider = { TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-tok") },
            rawExecutor = { spec ->
                tmdbUrls.add(spec.url)
                when {
                    spec.url.endsWith("/movie/530915/external_ids") ->
                        HttpRawResponse(200, spec.url, ByteArray(0), """{"imdb_id":"tt8579674"}""")
                    spec.url.endsWith("/tv/100/external_ids") ->
                        HttpRawResponse(200, spec.url, ByteArray(0), """{"imdb_id":"tt5753856"}""")
                    else -> HttpRawResponse(404, spec.url, ByteArray(0), "{}")
                }
            },
        )
        assertEquals("tt8579674", enricher.resolveImdbId(VodKind.MOVIE, "1917", "2019", explicitTmdbId = 530915))
        assertEquals("tt5753856", enricher.resolveImdbId(VodKind.SERIES, "Dark", "2017", explicitTmdbId = null))
        assertEquals("tt5753856", cacheDao.getByKey(seriesKey)?.imdbId)
        assertEquals(2, tmdbUrls.size)
        // Subsequent call uses persisted imdbId from cacheDao without extra HTTP calls
        assertEquals("tt5753856", enricher.resolveImdbId(VodKind.SERIES, "Dark", "2017", explicitTmdbId = null))
        assertEquals(2, tmdbUrls.size)

        val introUrls = CopyOnWriteArrayList<String>()
        val introClient = IntroDbClient(
            enabledProvider = { true },
            isOnlineProvider = { true },
            rawExecutor = { spec ->
                introUrls.add(spec.url)
                HttpRawResponse(200, spec.url, ByteArray(0), """[{"type":"intro","start_ms":1000,"end_ms":5000}]""")
            },
        )
        assertEquals(1, introClient.fetchSegments(imdbId = "tt8579674").size)
        assertEquals(1, introClient.fetchSegments(imdbId = "tt5753856", season = 1, episode = 2).size)
        assertTrue(introClient.fetchSegments(imdbId = "tt5753856", season = 1, episode = null).isEmpty())
        assertEquals(
            listOf(
                "https://api.introdb.app/segments?imdb_id=tt8579674&is_movie=true",
                "https://api.introdb.app/segments?imdb_id=tt5753856&season=1&episode=2",
            ),
            introUrls,
        )
    }
}

private class ThreadSafeVodDownloadDao : VodDownloadDao by SharedFakeVodDownloadDao()

private class InMemoryVodMetadataCacheDao : VodMetadataCacheDao {
    private val map = LinkedHashMap<String, VodMetadataCacheEntity>()

    override suspend fun getByKey(cacheKey: String): VodMetadataCacheEntity? = map[cacheKey]

    override suspend fun upsert(entity: VodMetadataCacheEntity) {
        map[entity.cacheKey] = entity
    }

    override suspend fun pruneOlderThan(cutoffSec: Long) {
        map.entries.removeAll { it.value.fetchedAtEpochSec < cutoffSec }
    }
}
