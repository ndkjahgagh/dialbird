package com.dialbird.app.vm

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import okio.Path.Companion.toPath
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Dedicated P0/P1 regression tests for [OfflineDownloadPolicy] and [VodDownloadController]. */
class VodDownloadControllerRemediationTest {
    @Test
    fun wifiRuleMustBeEnabledAndMatchBothServerAndProfile() {
        val row = VodDownloadEntity(
            downloadId = "dl", sourceId = "plex", itemKind = "plex_episode", itemId = "episode",
            seriesId = "42", title = "Episode", streamRef = "", localPath = "", status = "PAUSED",
            plexServerMachineId = "A",
        )
        val rule = com.dialbird.app.data.db.PlexDownloadRuleEntity(serverMachineId = "A", seriesRatingKey = "42")
        assertTrue(requiresWifiOnResume(row, listOf(rule)))
        assertFalse(requiresWifiOnResume(row, listOf(rule.copy(enabled = false), rule.copy(serverMachineId = "B"),
            rule.copy(profileId = "other"))))
    }


    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakePlaybackHost(
        var singlePlayerOpen: Boolean = false,
    ) : PlaybackHost {
        val closeCalls = AtomicInteger(0)
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isSinglePlayerOpen(): Boolean = singlePlayerOpen
        override fun closeSinglePlayer() {
            closeCalls.incrementAndGet()
            singlePlayerOpen = false
        }
        override fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) = Unit
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
        override fun slot0PositionMs(): Long? = null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    }

    @Test
    fun p0_05_offlineDownloadPolicyRejectsLockedPickerAndMutationRestrictedSessions() {
        val lockedPlaceholder = MainUiState(
            activeProfile = ProfileController.lockedPlaceholderProfile(),
            parent = ParentRules(enabled = false),
        )
        assertFalse(
            OfflineDownloadPolicy.allowsEnqueue("Kids", "G", lockedPlaceholder),
            "Cold-start locked profile placeholder must never enqueue offline downloads",
        )

        val kidsRestricted = MainUiState(
            activeProfile = UserProfileEntity(id = "kid", name = "Kid", isKidsProfile = true),
            kidsSettingsUnlocked = false,
            parent = ParentRules(enabled = false),
        )
        assertFalse(
            OfflineDownloadPolicy.allowsEnqueue("Kids", "G", kidsRestricted),
            "Kids profile (mutation-restricted) must not enqueue downloads it cannot pause/delete",
        )

        val parentLocked = MainUiState(
            activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
            parent = ParentRules(enabled = true, unlocked = false, lockReplays = false, maxRating = "PG-13"),
        )
        assertFalse(
            OfflineDownloadPolicy.allowsEnqueue("Movies", "PG", parentLocked),
            "Locked parental controls session must reject offline download enqueue",
        )

        val unlocked = parentLocked.copy(parent = parentLocked.parent.copy(unlocked = true))
        assertTrue(OfflineDownloadPolicy.allowsEnqueue("Movies", "PG", unlocked))
    }

    @Test
    fun p1_01_enqueuePlexDownloadPreservesInheritedSectionAndRatingInOriginalAndTranscodedModes(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-voddl-p1-01-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-p1-01")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var okHttp: OkHttpClient? = null
        var controller: VodDownloadController? = null
        try {
            val show = PlexMediaItem(
                ratingKey = "show-100",
                key = "/library/metadata/show-100",
                type = "show",
                title = "Mature Drama",
                contentRating = "TV-MA",
                librarySectionTitle = "TV Shows",
            )
            val episode = PlexMediaItem(
                ratingKey = "ep-101",
                key = "/library/metadata/ep-101",
                type = "episode",
                title = "Pilot",
                grandparentRatingKey = "show-100",
                grandparentTitle = "Mature Drama",
                parentIndex = 1,
                index = 1,
                contentRating = "", // Blank on episode: must inherit TV-MA from show!
                librarySectionTitle = "", // Blank on episode: must inherit "TV Shows" from show!
                media = listOf(
                    PlexMediaVersion(
                        parts = listOf(
                            PlexMediaPart(id = 1L, key = "/library/parts/1/file.mkv", container = "mkv"),
                        ),
                    ),
                ),
            )
            okHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.url.encodedPath.contains("start.m3u8")) {
                    "#EXTM3U\n#EXT-X-ENDLIST\n"
                } else {
                    "video-bytes-0123456789"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(null))
                    .build()
            }.build()
            val httpClient = IptvHttpClient(okHttp)
            val plexCfg = PlexConfig(
                enabled = true,
                accountToken = "tok-owner",
                serverAccessToken = "tok-server",
                serverMachineId = "srv-1",
                wanBaseUrls = listOf("https://plex.example.invalid:32400"),
            )
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(plex = true),
                    plex = PlexUiState(
                        isConfigured = true,
                        serverMachineId = "srv-1",
                        activeBaseUrl = "https://plex.example.invalid:32400",
                        detailItem = show,
                    ),
                ),
            )
            val platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = httpClient,
                platform = platform,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                plexClientFactory = { PlexClient(httpClient) },
                plexConfigProvider = { plexCfg },
                plexRouteProvider = { "https://plex.example.invalid:32400" to PlexRouteTier.WAN },
            ).also { controller = it }

            // 1. ORIGINAL mode must save inherited subtitle = "TV Shows" and inherited contentRating = "TV-MA".
            val origId = ctrl.enqueuePlexDownload(
                item = episode,
                mode = PlexDownloadMode.ORIGINAL,
                resolvedRequest = ResolvedPlaybackRequest(
                    url = "https://plex.example.invalid:32400/library/parts/1/file.mkv",
                    userAgent = "DialbirdTest",
                ),
                serverMachineId = "srv-1",
                plexConfig = plexCfg,
                plexBaseUrl = "https://plex.example.invalid:32400",
            )
            assertTrue(origId.isNotBlank())
            ctrl.activeJobForTest(origId)?.join()
            val origRow = db.vodDownloadDao().getById(origId)
            assertNotNull(origRow)
            assertEquals("TV Shows", origRow.subtitle, "ORIGINAL Plex download must store inherited section title")
            assertEquals("TV-MA", OfflineDownloadMetadataCodec.decode(origRow.markersJson).contentRating)

            // A second quality for the same episode must not discard the playable original.
            val originalFile = java.io.File(origRow.localPath)
            originalFile.writeText("retained-original")
            db.vodDownloadDao().upsert(origRow.copy(status = VodDownloadEntity.STATUS_COMPLETED))
            val lowerQualityId = ctrl.enqueuePlexDownload(
                item = episode, mode = PlexDownloadMode.TRANSCODED_720P_4M, serverMachineId = "srv-1",
                plexConfig = plexCfg, plexBaseUrl = "https://plex.example.invalid:32400",
            )
            assertTrue(lowerQualityId.isNotBlank() && lowerQualityId != origId)
            ctrl.activeJobForTest(lowerQualityId)?.join()
            val changed = requireNotNull(db.vodDownloadDao().getById(lowerQualityId))
            assertTrue(changed.streamRef.isEmpty())
            assertEquals(PlexDownloadMode.TRANSCODED_720P_4M.name, changed.downloadMode)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, db.vodDownloadDao().getById(origId)?.status)
            assertEquals("retained-original", originalFile.readText())

            // 2. Transcoded mode must pass effectiveSection & effectiveRating to PlexTranscodeDownloader.enqueue.
            val ep2 = episode.copy(ratingKey = "ep-102", key = "/library/metadata/ep-102", index = 2)
            val txId = ctrl.enqueuePlexDownload(
                item = ep2,
                mode = PlexDownloadMode.TRANSCODED_720P_4M,
                serverMachineId = "srv-1",
                plexConfig = plexCfg,
                plexBaseUrl = "https://plex.example.invalid:32400",
            )
            assertTrue(txId.isNotBlank())
            ctrl.activeJobForTest(txId)?.join()
            val txRow = db.vodDownloadDao().getById(txId)
            assertNotNull(txRow)
            assertEquals("TV Shows", txRow.subtitle, "Transcoded Plex download must preserve inherited section title")
            assertEquals(
                "TV-MA",
                OfflineDownloadMetadataCodec.decode(txRow.markersJson).contentRating,
                "Transcoded Plex download must preserve inherited content rating instead of wiping it to blank",
            )
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            okHttp?.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p1_23_synchronizedManagerCacheAndActiveOfflinePlayerStopOnDelete(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-voddl-p1-23-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-p1-23")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okHttp = OkHttpClient()
        var controller: VodDownloadController? = null
        try {
            val httpClient = IptvHttpClient(okHttp)
            val playbackHost = FakePlaybackHost(singlePlayerOpen = true)
            val downloadId = "dl_active_1"
            val entity = VodDownloadEntity(
                downloadId = downloadId,
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "src1",
                itemKind = "iptv_movie",
                itemId = "m1",
                title = "Playing Movie",
                subtitle = "Movies",
                streamRef = "https://example.invalid/movie.mp4",
                localPath = dlDir.resolve("movie.mp4").absolutePath,
                status = VodDownloadEntity.STATUS_COMPLETED,
                updatedAtEpochMs = 1000L,
            )
            db.vodDownloadDao().upsert(entity)
            val otherCopy = entity.copy(
                downloadId = "dl_other_copy",
                itemId = "m2",
                localPath = dlDir.resolve("other.mp4").absolutePath,
            )
            db.vodDownloadDao().upsert(otherCopy)
            val ui = FakeUi(
                MainUiState(
                    vodDownloads = listOf(entity, otherCopy),
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        isOfflinePlayback = true,
                        title = "Playing Movie",
                        activeChannelId = downloadId,
                    ),
                ),
            )
            val platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = httpClient,
                platform = platform,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = playbackHost,
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            ).also { controller = it }

            // Concurrent getOrCreateManager / getOrCreateTranscodeDownloader must return identical instances.
            val managers = (1..8).map { async(Dispatchers.IO) { ctrl.getOrCreateManager() } }.awaitAll()
            val transcoders = (1..8).map { async(Dispatchers.IO) { ctrl.getOrCreateTranscodeDownloader() } }.awaitAll()
            val firstMgr = managers.first()
            val firstTx = transcoders.first()
            assertNotNull(firstMgr)
            assertNotNull(firstTx)
            managers.forEach { assertSame(firstMgr, it) }
            transcoders.forEach { assertSame(firstTx, it) }

            ctrl.deleteVodDownload(otherCopy.downloadId)
            withTimeout(10_000) {
                while (db.vodDownloadDao().getById(otherCopy.downloadId) != null) delay(10)
            }
            assertEquals(0, playbackHost.closeCalls.get(), "deleting another copy must keep playback open")

            ctrl.deleteVodDownload(downloadId)
            withTimeout(10_000) {
                while (db.vodDownloadDao().getById(downloadId) != null) delay(10)
            }
            assertEquals(1, playbackHost.closeCalls.get(), "active offline playback must be closed before deleting file")
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            okHttp.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun p1_23_deleteAllForProfileCancelsInFlightSmartSyncJob(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-voddl-smart-cancel-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-smart-cancel")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okHttp = OkHttpClient()
        var controller: VodDownloadController? = null
        try {
            val started = CompletableDeferred<Unit>()
            val smartSyncCompleted = AtomicBoolean(false)
            val releaseProvider = java.util.concurrent.CountDownLatch(1)
            val httpClient = IptvHttpClient(okHttp)
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(plex = true),
                    plex = PlexUiState(isConfigured = true, serverMachineId = "srv-1"),
                ),
            )
            val platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = httpClient,
                platform = platform,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                plexConfigProvider = {
                    started.complete(Unit)
                    check(releaseProvider.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    smartSyncCompleted.set(true)
                    PlexConfig()
                },
            ).also { controller = it }
            ctrl.triggerPlexSmartRulesEvaluationAsync()
            withTimeout(5_000) { started.await() }
            // Must cancel and join smartSyncJob before returning (proving join awaited in-flight job).
            val deletion = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                ctrl.deleteAllForProfile("prof_deleted")
            }
            try {
                assertFalse(deletion.isCompleted)
            } finally {
                releaseProvider.countDown()
            }
            withTimeout(5_000) { deletion.await() }
            assertTrue(smartSyncCompleted.get(), "deleteAllForProfile must join in-flight smartSyncJob before returning")
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            okHttp.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deletingAProfileRemovesEveryDeletableFileBeforeReportingALockedOne(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-voddl-locked-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-locked")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okHttp = OkHttpClient()
        var controller: VodDownloadController? = null
        try {
            for ((index, id) in listOf("first", "locked", "last").withIndex()) {
                val file = dlDir.resolve("$id.mp4")
                // A non-empty directory cannot be deleted as a file on any platform.
                if (id == "locked") file.resolve("held").mkdirs() else file.writeText("DATA")
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = id, profileId = "gone", sourceId = "src1", itemKind = "iptv_movie", itemId = id,
                        title = id, streamRef = "https://example.invalid/$id.mp4", localPath = file.absolutePath,
                        status = VodDownloadEntity.STATUS_COMPLETED, updatedAtEpochMs = 1_000L - index,
                    ),
                )
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = FakeUi(MainUiState()),
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(okHttp),
                platform = object : VodDownloadPlatformHost {
                    override fun downloadsDirPath(): String = dlDir.absolutePath
                    override fun isWifiConnected(): Boolean = true
                    override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
                },
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            ).also { controller = it }
            assertFailsWith<OfflineMediaRemovalFailed> { ctrl.deleteAllForProfile("gone") }
            assertEquals(listOf("locked"), db.vodDownloadDao().getForProfile("gone").map { it.downloadId })
            assertFalse(dlDir.resolve("last.mp4").exists())
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            okHttp.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resumeWhileCancelledTransferIsFinishingCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dir = Files.createTempDirectory("dialbird-pause-resume-").toFile()
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(dispatcher)
            .build()
        val finishCleanup = CompletableDeferred<Unit>()
        val finishStream = CompletableDeferred<Unit>()
        try {
            var opens = 0
            val ui = FakeUi(MainUiState())
            val manager = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir.absolutePath.toPath(),
                ioDispatcher = dispatcher,
                minHostRequestIntervalMs = 0L,
                usableSpaceBytesProvider = { -1L },
                streamOpener = { url, _, _, _ ->
                    if (++opens == 1) awaitCancellation()
                    finishStream.await()
                    HttpBufferedResponse(okio.Buffer().writeUtf8("DATA"), code = 200, finalUrl = url, contentLength = 4L)
                },
            )
            val controller = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(),
                toasts = ToastController(scope, mainImmediate = dispatcher),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = dispatcher,
                mainImmediate = dispatcher,
                managerOverride = manager,
            )
            val id = controller.enqueueVodDownload(
                sourceId = "pause-resume", itemKind = "iptv_movie", itemId = "movie",
                title = "Movie", streamRef = "https://example.com/movie.mp4",
            )
            testScheduler.runCurrent()
            assertEquals(1, opens)

            // Keep cancelAndJoin pending after the transfer has published PAUSED.
            val firstJob = assertNotNull(controller.activeJobForTest(id))
            CoroutineScope(firstJob + dispatcher).launch {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { finishCleanup.await() }
                }
            }
            testScheduler.runCurrent()
            controller.pauseVodDownload(id)
            testScheduler.runCurrent()
            assertEquals(VodDownloadEntity.STATUS_PAUSED, ui.value.vodDownloads.single().status)
            assertFalse(firstJob.isCompleted)

            // Resume immediately. A late pause must never cancel the second stream.
            controller.resumeVodDownload(id)
            testScheduler.runCurrent()
            finishCleanup.complete(Unit)
            testScheduler.runCurrent()
            finishStream.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(2, opens)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, db.vodDownloadDao().getById(id)?.status)
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, ui.value.vodDownloads.single().status)
        } finally {
            finishCleanup.complete(Unit)
            finishStream.complete(Unit)
            scope.coroutineContext[Job]?.cancelAndJoin()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun resumedPlexOriginalUsesTheCurrentRouteEvenWhenTheOldOneIsNoLongerConfigured(): Unit = runBlocking {
        resumePlexOriginalOverWan(configuredLan = listOf("http://192.168.1.10:32400"))
        resumePlexOriginalOverWan(configuredLan = emptyList())
    }

    private suspend fun resumePlexOriginalOverWan(configuredLan: List<String>) {
        data class Opened(val url: String, val headers: Map<String, String>, val allowPrivateLan: Boolean)
        val wan = "https://plex.example.invalid:32400"
        val dir = Files.createTempDirectory("dialbird-plex-route-").toFile()
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-plex-route")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val okHttp = OkHttpClient()
        var controller: VodDownloadController? = null
        try {
            val opened = java.util.concurrent.CopyOnWriteArrayList<Opened>()
            val manager = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dir.absolutePath.toPath(),
                usableSpaceBytesProvider = { -1L },
                streamOpener = { url, _, headers, allowPrivateLan ->
                    opened += Opened(url, headers, allowPrivateLan)
                    if ("/library/streams/" in url) {
                        HttpBufferedResponse(okio.Buffer().writeUtf8("SUBS"), code = 200, finalUrl = url, contentLength = 4L)
                    } else {
                        HttpBufferedResponse(
                            okio.Buffer().writeUtf8("5678"), code = 206, finalUrl = url, contentLength = 4L,
                            contentRangeHeader = "bytes 4-7/8", etagHeader = "\"v1\"",
                        )
                    }
                },
            )
            val target = manager.resolveSafeTargetPath("plex_resume", "Movie", "mkv")
            java.io.File("$target.part").writeText("1234")
            java.io.File("$target.ckpt").writeText("""{"etag":"\"v1\"","totalBytes":8}""")
            val row = VodDownloadEntity(
                downloadId = "plex_resume",
                profileId = UserProfileEntity.DEFAULT_ID,
                sourceId = "plex",
                itemKind = "plex_movie",
                itemId = "42",
                title = "Movie",
                streamRef = "http://192.168.1.10:32400/library/parts/1/2/My%20File.mkv?download=1",
                localPath = target.toString(),
                bytesDownloaded = 4L,
                totalBytes = 8L,
                status = VodDownloadEntity.STATUS_PAUSED,
                subtitleSidecarsJson =
                    """[{"streamId":7,"codec":"srt","url":"http://192.168.1.10:32400/library/streams/7?encoding=utf-8"}]""",
                plexServerMachineId = "srv-1",
                plexUserUuid = "user-b",
            )
            db.vodDownloadDao().upsert(row)
            val config = PlexConfig(
                enabled = true,
                accountToken = "tok-account",
                serverAccessToken = "tok-owner",
                ownerUserUuid = "user-a",
                homeUserTokens = mapOf("user-b" to "tok-user-b"),
                serverMachineId = "srv-1",
                lanBaseUrls = configuredLan,
                wanBaseUrls = listOf(wan),
            )
            val ctrl = VodDownloadController(
                parent = scope,
                ui = FakeUi(
                    MainUiState(
                        enabledModules = EnabledAppModules(plex = true),
                        plex = PlexUiState(isConfigured = true, serverMachineId = "srv-1", activeHomeUserUuid = "user-b"),
                    ),
                ),
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(okHttp),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = manager,
                plexConfigProvider = { config },
                plexRouteProvider = { wan to PlexRouteTier.WAN },
            ).also { controller = it }

            ctrl.resumeVodDownload("plex_resume")
            withTimeout(10_000) {
                while (db.vodDownloadDao().getById("plex_resume")?.status != VodDownloadEntity.STATUS_COMPLETED) delay(10)
            }

            val media = opened.first()
            assertEquals("$wan/library/parts/1/2/My%20File.mkv?download=1", media.url)
            assertEquals("bytes=4-", media.headers["Range"])
            assertEquals("tok-user-b", media.headers["X-Plex-Token"])
            assertFalse(media.allowPrivateLan)
            assertEquals("12345678", java.io.File(target.toString()).readText())
            assertTrue(opened.drop(1).any { it.url.startsWith("$wan/library/streams/7") }, "subtitles must follow the route")
            assertTrue(opened.none { "192.168.1.10" in it.url })
        } finally {
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            okHttp.shutdownForTest()
            mainExec.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun h14_iptvVodDownloadHoldsStreamCapacityLeaseAndIsPreemptedByRecorder(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h14-capacity-").toFile()
        val dlDir = tempDir.resolve("downloads").apply { mkdirs() }
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("voddl-h14")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val recorderOwner = Any()
        val otherViewer = Any()
        val mgrOkHttp = OkHttpClient()
        val ctrlOkHttp = OkHttpClient()
        val releaseStream = CompletableDeferred<Unit>()
        var controller: VodDownloadController? = null
        try {
            val streamOpened = CompletableDeferred<Unit>()
            val streamCancelled = CompletableDeferred<Unit>()
            val source = PlaylistSourceEntity(
                id = "src-iptv-h14",
                name = "SingleConn",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                maxConnections = 1,
                providerConnectionLimit = 1,
            )
            val ui = FakeUi(
                MainUiState(
                    sources = listOf(source),
                    enabledModules = EnabledAppModules(iptvVod = true),
                ),
            )
            val manager = com.dialbird.app.vod.VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dlDir.absolutePath.toPath(),
                httpClient = IptvHttpClient(mgrOkHttp),
                streamOpener = { url, _, _, _ ->
                    streamOpened.complete(Unit)
                    try {
                        releaseStream.await()
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        streamCancelled.complete(Unit)
                        throw c
                    }
                    com.dialbird.app.data.ingest.HttpBufferedResponse(
                        source = okio.Buffer().writeUtf8("DATA"),
                        code = 200,
                        finalUrl = url,
                        contentLength = 4L,
                    )
                },
            )
            val platform = object : VodDownloadPlatformHost {
                override fun downloadsDirPath(): String = dlDir.absolutePath
                override fun isWifiConnected(): Boolean = true
                override fun maxOfflineStorageBytes(): Long = 500L * 1024L * 1024L
            }
            val ctrl = VodDownloadController(
                parent = scope,
                ui = ui,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(ctrlOkHttp),
                platform = platform,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                playback = FakePlaybackHost(),
                openOfflineFile = {},
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                managerOverride = manager,
            ).also { controller = it }
            val downloadId = ctrl.enqueueVodDownload(
                sourceId = "src-iptv-h14",
                itemKind = "iptv_movie",
                itemId = "m1",
                title = "Action Movie",
                streamRef = "https://example.com/movie.mp4",
                resolvedRequest = com.dialbird.app.data.config.ResolvedPlaybackRequest(
                    url = "https://example.com/movie.mp4",
                    userAgent = "Dialbird/3.5.7",
                ),
            )
            withTimeout(5_000) { streamOpened.await() }

            // T05: While an IPTV VOD BACKGROUND_DOWNLOAD holds the 1-connection quota, another
            // BACKGROUND_DOWNLOAD is rejected (downloads never displace any active consumer)...
            val quota = ProviderQuota.forSource("src-iptv-h14", listOf(source), emptyMap())
            assertFalse(
                StreamCapacity.device.watch(
                    owner = otherViewer,
                    quota = quota,
                    consumerKind = com.dialbird.app.recording.StreamConsumerKind.BACKGROUND_DOWNLOAD,
                    isAudible = { false },
                ) {},
            )

            // ...and a recorder preempts and cancels the suspended IPTV VOD download cleanly without manual unblocking.
            val downloadJob = ctrl.activeJobForTest(downloadId)
            assertTrue(StreamCapacity.device.record(recorderOwner, quota))
            withTimeout(5_000) { streamCancelled.await() }
            withTimeout(5_000) {
                if (downloadJob != null) {
                    downloadJob.join()
                } else {
                    while (ctrl.activeJobForTest(downloadId) != null) delay(15)
                }
            }
            val row = db.vodDownloadDao().getById(downloadId)
            assertEquals(com.dialbird.app.data.db.VodDownloadEntity.STATUS_PAUSED, row?.status)
        } finally {
            releaseStream.cancel()
            com.dialbird.app.recording.StreamCapacity.device.release(otherViewer)
            com.dialbird.app.recording.StreamCapacity.device.release(recorderOwner)
            closeDatabaseAfterWork(scope, db, onBeforeJoin = { controller?.onCleared() })
            mgrOkHttp.shutdownForTest()
            ctrlOkHttp.shutdownForTest()
            mainExec.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
