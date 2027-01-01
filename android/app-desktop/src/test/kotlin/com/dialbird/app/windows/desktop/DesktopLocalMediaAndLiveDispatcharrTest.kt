package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalMediaRepository
import com.dialbird.app.localmedia.readLocalDirectory
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
import com.dialbird.app.windows.desktop.player.FakeLibMpvApi
import com.dialbird.app.windows.desktop.player.LibMpvApi
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 2 verification suite for Desktop Local Media (G01), Tri-State Viewer Capacity Lease
 * states (T05), TuneTimingBreakdown instrumentation, and opt-in live Dispatcharr playback/retune.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopLocalMediaAndLiveDispatcharrTest {

    @After
    fun tearDown() {
        LibMpvNative.apiForTest = null
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun incompleteDirectoryTraversalNeverReconcilesMissingAssets() = runBlocking {
        val folder = Files.createTempDirectory("dialbird-depth").toFile()
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val fs = DesktopLocalMediaPlatform(InMemoryPreferencesStore(), DesktopLocalMediaAccessRegistry()).platformFs
            val repo = LocalMediaRepository(db, fs)
            val movie = folder.resolve("Inside.mkv").apply { writeText("fixture") }
            assertEquals(listOf(movie), readLocalDirectory(folder, remaining = 1))
            assertTrue(runCatching { readLocalDirectory(folder, remaining = 0) }.exceptionOrNull() is IllegalStateException)
            val rootId = repo.addLibraryRoot(folder.absolutePath, "Test").rootId
            assertTrue(repo.scanRoot(rootId).completed)
            check(movie.delete())
            var deepest = folder
            repeat(32) { deepest = deepest.resolve("d") }
            check(deepest.mkdirs())
            assertFalse(repo.scanRoot(rootId).completed)
            val prior = db.localMediaDao().getAssetsForRoot(rootId).single()
            assertNotEquals(LocalMediaAssetEntity.AVAILABILITY_MISSING, prior.availabilityStatus)
        } finally {
            db.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun losingTheFolderAfterProbeDoesNotMarkMediaMissing() = runBlocking {
        val temp = Files.createTempDirectory("dialbird-scan-loss").toFile()
        val folder = temp.resolve("library").apply { check(mkdir()) }
        val offline = temp.resolve("offline")
        folder.resolve("Inside.mkv").writeText("fixture")
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val real = DesktopLocalMediaPlatform(InMemoryPreferencesStore(), DesktopLocalMediaAccessRegistry()).platformFs
            var detach = false
            val fs = object : LocalMediaPlatformFs by real {
                override suspend fun enumerateDirectoryBatches(
                    platformAccessRef: String,
                    batchSize: Int,
                    onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
                ) {
                    if (detach) check(folder.renameTo(offline))
                    try {
                        real.enumerateDirectoryBatches(platformAccessRef, batchSize, onBatch)
                    } finally {
                        if (detach) check(offline.renameTo(folder))
                    }
                }
            }
            val repo = LocalMediaRepository(db, fs)
            val rootId = repo.addLibraryRoot(folder.absolutePath, "Test").rootId
            assertTrue(repo.scanRoot(rootId).completed)
            val dao = db.localMediaDao()
            assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, dao.getAssetsForRoot(rootId).single().availabilityStatus)
            detach = true
            val result = repo.scanRoot(rootId)
            assertNotEquals(LocalMediaAssetEntity.AVAILABILITY_MISSING, dao.getAssetsForRoot(rootId).single().availabilityStatus)
            assertFalse(result.completed)
        } finally {
            db.close()
            temp.deleteRecursively()
        }
    }

    @Test
    fun desktopAppServices_constructsRealDesktopLocalMediaPlatform_andResolvesHostVolumeIdentity() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-desktop-local-ctor-").toFile()
        try {
            val prefs = InMemoryPreferencesStore()
            val registry = DesktopLocalMediaAccessRegistry()
            val platform: LocalMediaPlatform = DesktopAppServices.createDesktopLocalMediaPlatform(
                prefs = prefs,
                accessRegistry = registry,
            )

            assertFalse("Production Desktop must not use NoOpLocalMediaPlatform", platform === NoOpLocalMediaPlatform)
            assertTrue("Expected DesktopLocalMediaPlatform instance", platform is DesktopLocalMediaPlatform)
            assertTrue(platform.supportsFolderPicker)
            assertTrue(platform.supportsSingleFilePicker)
            assertTrue(
                "Desktop local media deviceId should carry desktop- prefix: ${platform.platformFs.deviceId}",
                platform.platformFs.deviceId.startsWith("desktop-"),
            )

            // Re-constructing with the same PreferencesStore preserves the persisted desktop deviceId.
            val second = DesktopAppServices.createDesktopLocalMediaPlatform(
                prefs = prefs,
                accessRegistry = registry,
            )
            assertEquals(platform.platformFs.deviceId, second.platformFs.deviceId)

            // Real host volume identity resolves to a stable non-blank ID on Windows/Linux/macOS.
            val hostVolume = DesktopLocalVolumeIdentity.resolveVolumeIdentity(tempDir)
            assertNotNull("Expected non-null DesktopLocalVolumeIdentity for host temp directory", hostVolume)
            assertTrue("Expected non-blank host volumeId", hostVolume!!.volumeId.isNotBlank())

            // Bounded head+tail SHA-256 fingerprint distinguishes same-size files with different tails.
            val fileA = File(tempDir, "sample-a.mkv").apply { writeBytes(ByteArray(140_000) { 0x1A }) }
            val fileB = File(tempDir, "sample-b.mkv").apply {
                val payload = ByteArray(140_000) { 0x1A }
                payload[payload.lastIndex] = 0x2B
                writeBytes(payload)
            }
            val fpA = platform.platformFs.computeLightweightFingerprint(
                platformAccessRef = tempDir.absolutePath,
                relativePath = fileA.name,
                providerFileId = "",
                sizeBytes = fileA.length(),
            )
            val fpB = platform.platformFs.computeLightweightFingerprint(
                platformAccessRef = tempDir.absolutePath,
                relativePath = fileB.name,
                providerFileId = "",
                sizeBytes = fileB.length(),
            )
            assertTrue("Expected non-blank fingerprint for fileA", fpA.isNotBlank())
            assertTrue("Expected non-blank fingerprint for fileB", fpB.isNotBlank())
            assertNotEquals("Different tail bytes must yield distinct fingerprints", fpA, fpB)

            // B-H11 & B-M20: probeRoot/inspectSingleFile must NOT widen transientSingleFiles; reject unsafe refs & ADS.
            assertNull(DesktopLocalMediaPlatform.resolveLocalFile("http://example.invalid/stream.ts"))
            assertNull(DesktopLocalMediaPlatform.resolveLocalFile("file:///tmp/movie.mkv?x=1"))
            assertNull(DesktopLocalMediaPlatform.resolveLocalFile("file://evil-host/share/movie.mkv"))
            assertNull(DesktopLocalMediaPlatform.resolveContainedTargetFile(tempDir.absolutePath, "sample-a.mkv:hidden"))
            assertNull(DesktopLocalMediaPlatform.resolveContainedTargetFile(tempDir.absolutePath, "sample-a\u0000.mkv"))

            assertEquals(
                com.dialbird.app.localmedia.LocalPermissionStatus.GRANTED,
                platform.platformFs.probeRoot(fileA.absolutePath, com.dialbird.app.localmedia.LocalRootScope.SINGLE_FILE).permissionStatus,
            )
            assertNotNull(platform.platformFs.inspectSingleFile(fileA.absolutePath))
            assertFalse(
                "probeRoot/inspectSingleFile must not authorize transient single files",
                registry.isAuthorizedTransientSingleFile(fileA),
            )

            // B-H11: DB error fails closed instead of falling back to stale cached roots.
            val staleRegistry = DesktopLocalMediaAccessRegistry().apply {
                updateFromEntities(
                    listOf(
                        LocalMediaRootEntity(
                            rootId = "lmr-dir-cached",
                            deviceId = platform.platformFs.deviceId,
                            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                            platformAccessRef = tempDir.absolutePath,
                            displayName = "Temp",
                            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                        ),
                    ),
                )
            }
            val failingDbPlatform = DesktopLocalMediaPlatform(
                prefs = prefs,
                accessRegistry = staleRegistry,
                dbProvider = { throw IllegalStateException("DB unavailable") },
            )
            val assetA = LocalMediaAssetEntity(
                assetId = "lma-a",
                rootId = "lmr-dir-cached",
                relativePath = fileA.name,
                fileName = fileA.name,
            )
            assertNull(
                "resolvePlayableUri must fail closed when DB verification throws",
                failingDbPlatform.platformFs.resolvePlayableUri(tempDir.absolutePath, assetA),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun g01_signedOutDesktopStore_openOnce_addFolder_restartResume_disconnect_volumeMismatch_reconnect() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-desktop-g01-").toFile()
        val soloDir = File(tempDir, "solo").apply { mkdirs() }
        val soloFile = File(soloDir, "SoloFeature.mkv").apply { writeBytes(ByteArray(16_384) { 0x31 }) }
        val siblingFile = File(soloDir, "UntouchedSibling.mkv").apply { writeBytes(ByteArray(16_384) { 0x32 }) }

        val libraryDir = File(tempDir, "movies").apply { mkdirs() }
        val cinemaVideo = File(libraryDir, "Cinema Classic (2024).mkv").apply {
            writeBytes(ByteArray(32_768) { 0x41 })
        }
        File(libraryDir, "Cinema Classic (2024).en.srt").writeText(
            "1\n00:00:01,000 --> 00:00:04,000\nWelcome to Cinema Classic.\n",
        )
        val movedAsideDir = File(tempDir, "movies-disconnected-storage")

        val dbFile = File(tempDir, "dialbird-g01.db")
        val prefs = InMemoryPreferencesStore()
        val activeVolumeId = AtomicReference("win-vol:desktop-drive-alpha")
        val volumeResolver: (File) -> DesktopLocalVolumeIdentity.VolumeIdentity? = {
            DesktopLocalVolumeIdentity.VolumeIdentity(
                volumeId = activeVolumeId.get(),
                displayLabel = "MediaDrive",
                fileSystemType = "NTFS",
                isRemovableOrExternal = true,
            )
        }

        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "dialbird-g01-desktop-main") }
        val main = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(main)

        var rootId = ""
        var cinemaEditionId = ""
        var cinemaPartAssetId = ""

        try {
            // ---------- Session 1: Signed-out Open-Once, Add-Folder, Playback, and Confirmed Progress ----------
            run {
                val mpv1 = FakeLibMpvApi()
                val dimsReady = AtomicBoolean(false)
                val mpv1Api = object : LibMpvApi by mpv1 {
                    override fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
                        if (dimsReady.get() && format == LibMpvNative.MPV_FORMAT_INT64) {
                            if (name == "width") {
                                data.setLong(0, 1920L)
                                return 0
                            }
                            if (name == "height") {
                                data.setLong(0, 1080L)
                                return 0
                            }
                        }
                        return mpv1.mpv_get_property(ctx, name, format, data)
                    }
                }
                LibMpvNative.apiForTest = mpv1Api
                val db1 = DialbirdDatabase.buildJvmDatabase(dbFile)
                val scope1 = CoroutineScope(SupervisorJob() + main)
                val registry1 = DesktopLocalMediaAccessRegistry()
                val platform1 = DesktopLocalMediaPlatform(
                    prefs = prefs,
                    accessRegistry = registry1,
                    dbProvider = { db1 },
                    volumeIdentityResolver = volumeResolver,
                )
                val rawEngine1 = LibMpvPlaybackEngine(
                    paths = WindowsPlatformPaths.detect(File(tempDir, "runtime-1")).ensureDirectories(),
                    useCustomGlRender = false,
                    audioEndpointMonitor = null,
                    extraAllowedLocalRootsProvider = registry1::allowedLocalRoots,
                )
                val leases1 = DesktopViewerCapacityLeases(StreamCapacity(), main)
                val engine1 = DesktopPlaybackEngine(rawEngine1, leases1)
                val store1 = withContext(main) {
                    DialbirdStore(
                        parentScope = scope1,
                        prefs = prefs,
                        secretStore = InMemorySecretStore(),
                        dbProvider = { db1 },
                        playbackEngine = engine1,
                        localMediaPlatform = platform1,
                        mainImmediate = main,
                    )
                }

                try {
                    withContext(main) {
                        store1.onForegroundStart()
                        store1.setEnabledAppModules(EnabledAppModules(localMedia = true))
                    }

                    // 1. Open-once single file (completely signed out): opens in mpv without importing siblings.
                    val openedSolo = store1.openLocalMediaSingleFile(
                        platformAccessRef = soloFile.absolutePath,
                        displayName = soloFile.name,
                    )
                    assertTrue("Signed-out openLocalMediaSingleFile must succeed", openedSolo)
                    awaitCondition { mpv1.loads.any { it.url.endsWith("SoloFeature.mkv") } }
                    assertFalse(
                        "Single-file open must never import sibling files",
                        store1.uiState.value.localMedia.editions.any {
                            it.edition.title.contains("UntouchedSibling", ignoreCase = true)
                        },
                    )
                    assertFalse(
                        "Single-file grant must never authorize sibling files in access registry",
                        registry1.isAuthorizedLocalFile(siblingFile.absolutePath),
                    )

                    // Verify T05 UNMETERED lease state and TuneTimingBreakdown progression on slot 0.
                    val slot0 = engine1.acquireSlot(0)
                    assertEquals(SlotLeaseState.UNMETERED, slot0.capacityLeaseState())
                    val initialTiming = slot0.tuneTimingBreakdown()
                    assertNotNull("Expected TuneTimingBreakdown immediately after open()", initialTiming)
                    assertTrue("requestStartMs must be recorded", initialTiming!!.requestStartMs > 0L)
                    mpv1.deliver(LibMpvNative.MPV_EVENT_START_FILE)
                    mpv1.deliver(LibMpvNative.MPV_EVENT_FILE_LOADED)
                    val loadedTiming = slot0.tuneTimingBreakdown()
                    assertNotNull(loadedTiming)
                    assertNotNull("MPV_EVENT_FILE_LOADED should record responseHeadersMs", loadedTiming!!.responseHeadersMs)
                    assertNotNull("MPV_EVENT_FILE_LOADED should record firstPacketMs", loadedTiming.firstPacketMs)
                    assertNull("Without confirmed video dims, firstKeyframeMs must stay null", loadedTiming.firstKeyframeMs)
                    assertNull("Without confirmed video dims, firstDecodedFrameMs must stay null", loadedTiming.firstDecodedFrameMs)

                    mpv1.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                    val restartNoDims = slot0.tuneTimingBreakdown()!!
                    assertNull("PLAYBACK_RESTART without confirmed video dims must not fabricate firstKeyframeMs", restartNoDims.firstKeyframeMs)
                    assertNull("PLAYBACK_RESTART without confirmed video dims must not fabricate firstDecodedFrameMs", restartNoDims.firstDecodedFrameMs)

                    dimsReady.set(true)
                    mpv1.deliver(LibMpvNative.MPV_EVENT_VIDEO_RECONFIG)
                    val progressedTiming = slot0.tuneTimingBreakdown()!!
                    assertNotNull("Confirmed video dims should record firstKeyframeMs", progressedTiming.firstKeyframeMs)
                    assertNotNull("Confirmed video dims should record firstDecodedFrameMs", progressedTiming.firstDecodedFrameMs)
                    assertTrue(progressedTiming.requestStartMs <= progressedTiming.responseHeadersMs!!)
                    assertTrue(progressedTiming.responseHeadersMs!! <= progressedTiming.firstPacketMs!!)
                    assertTrue(progressedTiming.firstPacketMs!! <= progressedTiming.firstKeyframeMs!!)
                    assertTrue(progressedTiming.firstKeyframeMs!! <= progressedTiming.firstDecodedFrameMs!!)

                    // 2. Add library folder root: discovers movie + sidecar subtitle with durable volumeId.
                    val addedRoot = store1.addLocalMediaRoot(
                        platformAccessRef = libraryDir.absolutePath,
                        displayName = "Movies",
                    )
                    rootId = addedRoot.rootId
                    assertEquals(LocalMediaRootEntity.STATUS_GRANTED, addedRoot.permissionStatus)
                    assertEquals("win-vol:desktop-drive-alpha", addedRoot.volumeId)

                    val cinemaDetails = store1.uiState.value.localMedia.editions.firstOrNull {
                        it.edition.rootId == rootId && it.edition.title.contains("Cinema Classic", ignoreCase = true)
                    }
                    assertNotNull("Expected Cinema Classic edition to be indexed", cinemaDetails)
                    cinemaEditionId = cinemaDetails!!.edition.editionId
                    cinemaPartAssetId = cinemaDetails.parts.first().assetId
                    assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, cinemaDetails.edition.availabilityStatus)
                    assertEquals(
                        "Expected 1 sidecar subtitle track",
                        1,
                        cinemaDetails.tracks.count { it.kind == LocalMediaTrackEntity.KIND_SUBTITLE },
                    )

                    // Play the indexed edition through DialbirdStore -> LibMpvPlaybackEngine.
                    val loadsBeforeCinema = mpv1.loads.size
                    withContext(main) { store1.playLocalMediaEdition(cinemaEditionId) }
                    awaitCondition {
                        mpv1.loads.size > loadsBeforeCinema &&
                            mpv1.loads.last().url.endsWith("Cinema Classic (2024).mkv")
                    }

                    // Persist confirmed local playback progress (125s into a 90m film).
                    store1.localMediaController.recordConfirmedLocalProgress(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        editionId = cinemaEditionId,
                        partAssetId = cinemaPartAssetId,
                        confirmedPartPositionMs = 125_000L,
                        durationMs = 5_400_000L,
                        completed = false,
                    )
                } finally {
                    withContext(main) { store1.onCleared() }
                    scope1.coroutineContext[Job]?.cancelAndJoin()
                    engine1.shutdown()
                    db1.close()
                }
            }

            // ---------- Session 2: Restart & Resume, Disconnect, Volume-Mismatch Rejection, Reconnect ----------
            run {
                val mpv2 = FakeLibMpvApi()
                LibMpvNative.apiForTest = mpv2
                val db2 = DialbirdDatabase.buildJvmDatabase(dbFile)
                val scope2 = CoroutineScope(SupervisorJob() + main)
                val registry2 = DesktopLocalMediaAccessRegistry()
                val platform2 = DesktopLocalMediaPlatform(
                    prefs = prefs,
                    accessRegistry = registry2,
                    dbProvider = { db2 },
                    volumeIdentityResolver = volumeResolver,
                )
                val rawEngine2 = LibMpvPlaybackEngine(
                    paths = WindowsPlatformPaths.detect(File(tempDir, "runtime-2")).ensureDirectories(),
                    useCustomGlRender = false,
                    audioEndpointMonitor = null,
                    extraAllowedLocalRootsProvider = registry2::allowedLocalRoots,
                )
                val leases2 = DesktopViewerCapacityLeases(StreamCapacity(), main)
                val engine2 = DesktopPlaybackEngine(rawEngine2, leases2)
                val store2 = withContext(main) {
                    DialbirdStore(
                        parentScope = scope2,
                        prefs = prefs,
                        secretStore = InMemorySecretStore(),
                        dbProvider = { db2 },
                        playbackEngine = engine2,
                        localMediaPlatform = platform2,
                        mainImmediate = main,
                    )
                }

                try {
                    withContext(main) {
                        store2.onForegroundStart()
                        store2.setEnabledAppModules(EnabledAppModules(localMedia = true))
                    }
                    store2.localMediaController.refresh(UserProfileEntity.DEFAULT_ID)

                    // 3. Restart & resume: root, edition, and 125_000ms confirmed progress survive restart.
                    val restoredEdition = store2.localMediaController.state.value.editions.firstOrNull {
                        it.edition.editionId == cinemaEditionId
                    }
                    assertNotNull("Indexed edition must persist across restart", restoredEdition)
                    assertEquals(125_000L, restoredEdition!!.progress?.confirmedPartPositionMs)

                    val openReqAfterRestart = store2.localMediaController.buildOpenRequest(
                        profileId = UserProfileEntity.DEFAULT_ID,
                        editionId = cinemaEditionId,
                    )
                    assertNotNull("buildOpenRequest should resolve after restart", openReqAfterRestart)
                    assertEquals(125_000L, openReqAfterRestart!!.resumePartPositionMs)
                    assertEquals(1, openReqAfterRestart.externalSubtitles.size)

                    withContext(main) { store2.playLocalMediaEdition(cinemaEditionId) }
                    awaitCondition { mpv2.loads.any { it.url.endsWith("Cinema Classic (2024).mkv") } }
                    val startOffsetSec = mpv2.strings["start"]?.toDoubleOrNull()
                    assertNotNull("Resumed local playback should pass a numeric start offset to mpv", startOffsetSec)
                    assertTrue(
                        "Expected resumed start offset near 125s (allowing rewind-on-resume), got $startOffsetSec",
                        startOffsetSec!! in 100.0..125.0,
                    )

                    // 4. Disconnect: move folder away, rescan -> root becomes DISCONNECTED while preserving edition & progress.
                    assertTrue("Failed to move libraryDir aside for disconnect simulation", libraryDir.renameTo(movedAsideDir))
                    store2.scanLocalMediaRoot(rootId).join()

                    val disconnectedRoot = db2.localMediaDao().getRootById(rootId)
                    assertNotNull(disconnectedRoot)
                    assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, disconnectedRoot!!.permissionStatus)
                    assertNull(
                        "Playback open request must be refused while root is disconnected",
                        store2.localMediaController.buildOpenRequest(UserProfileEntity.DEFAULT_ID, cinemaEditionId),
                    )
                    val disconnectedProgress = db2.localMediaDao().getProgress(UserProfileEntity.DEFAULT_ID, cinemaEditionId)
                    assertEquals(
                        "Confirmed resume progress must survive storage disconnect",
                        125_000L,
                        disconnectedProgress?.confirmedPartPositionMs,
                    )

                    // 5. Same-path different-volume rejection: mount an unrelated folder at the exact same path with a new volumeId.
                    assertTrue(libraryDir.mkdirs())
                    File(libraryDir, "UnrelatedDriveClip.mkv").writeBytes(ByteArray(12_000) { 0x55 })
                    activeVolumeId.set("win-vol:unrelated-drive-beta")

                    val wrongVolumeOk = store2.reconnectLocalMediaRoot(
                        rootId = rootId,
                        newPlatformAccessRef = libraryDir.absolutePath,
                    )
                    assertFalse("Same path mounted on a different volume MUST be rejected", wrongVolumeOk)
                    assertEquals(
                        LocalMediaRootEntity.STATUS_DISCONNECTED,
                        db2.localMediaDao().getRootById(rootId)?.permissionStatus,
                    )
                    assertFalse(
                        "Unrelated volume files must never be imported during rejected reconnect",
                        store2.uiState.value.localMedia.editions.any {
                            it.edition.title.contains("UnrelatedDriveClip", ignoreCase = true)
                        },
                    )
                    assertEquals(
                        "Resume progress must stay intact after rejected volume swap",
                        125_000L,
                        db2.localMediaDao().getProgress(UserProfileEntity.DEFAULT_ID, cinemaEditionId)?.confirmedPartPositionMs,
                    )

                    // 6. Reconnect original drive: restore original folder + volumeId -> GRANTED, AVAILABLE, and playable again.
                    assertTrue(libraryDir.deleteRecursively())
                    assertTrue(movedAsideDir.renameTo(libraryDir))
                    assertTrue(cinemaVideo.isFile)
                    activeVolumeId.set("win-vol:desktop-drive-alpha")

                    val reconnectedOk = store2.reconnectLocalMediaRoot(
                        rootId = rootId,
                        newPlatformAccessRef = libraryDir.absolutePath,
                    )
                    assertTrue("Original drive reconnect should succeed", reconnectedOk)
                    assertEquals(
                        LocalMediaRootEntity.STATUS_GRANTED,
                        db2.localMediaDao().getRootById(rootId)?.permissionStatus,
                    )
                    val reconnectedEdition = store2.uiState.value.localMedia.editions.firstOrNull {
                        it.edition.editionId == cinemaEditionId
                    }
                    assertNotNull(reconnectedEdition)
                    assertEquals(
                        LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
                        reconnectedEdition!!.edition.availabilityStatus,
                    )
                    assertEquals(125_000L, reconnectedEdition.progress?.confirmedPartPositionMs)

                    val loadsBeforeReconnectPlay = mpv2.loads.size
                    withContext(main) { store2.playLocalMediaEdition(cinemaEditionId) }
                    awaitCondition {
                        mpv2.loads.size > loadsBeforeReconnectPlay &&
                            mpv2.loads.last().url.endsWith("Cinema Classic (2024).mkv")
                    }
                } finally {
                    withContext(main) { store2.onCleared() }
                    scope2.coroutineContext[Job]?.cancelAndJoin()
                    engine2.shutdown()
                    db2.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
            main.close()
            mainExecutor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun t05_desktopCapacityLeasedSlotHandle_reportsUnmeteredHeldAndLostStates() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-desktop-t05-").toFile()
        val mpv = FakeLibMpvApi()
        LibMpvNative.apiForTest = mpv
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)
        val rawEngine = LibMpvPlaybackEngine(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            useCustomGlRender = false,
            audioEndpointMonitor = null,
        )
        val desktopEngine = DesktopPlaybackEngine(rawEngine, leases)
        try {
            val slot = desktopEngine.acquireSlot(0)
            assertEquals("Unused slot starts UNMETERED", SlotLeaseState.UNMETERED, slot.capacityLeaseState())

            // Unmetered playback (quota == null) reports UNMETERED.
            slot.open(
                ResolvedPlaybackRequest(
                    url = "http://example.invalid/unmetered.ts",
                    userAgent = "DialbirdTest/1.0",
                    quota = null,
                ),
                SlotPlaybackConfig(channelId = "free-ch", isLive = true, playWhenReady = true),
            )
            assertEquals(SlotLeaseState.UNMETERED, slot.capacityLeaseState())
            assertTrue(slot.ownsCapacityLease())

            // Quota-bound live stream acquires watch lease and reports HELD.
            val quota = ProviderQuota(account = "acct-t05-desktop", limit = 1)
            slot.open(
                ResolvedPlaybackRequest(
                    url = "http://example.invalid/metered.ts",
                    userAgent = "DialbirdTest/1.0",
                    quota = quota,
                ),
                SlotPlaybackConfig(channelId = "live-ch", isLive = true, playWhenReady = true),
            )
            assertEquals(SlotLeaseState.HELD, slot.capacityLeaseState())
            assertTrue(slot.ownsCapacityLease())

            // Starting a DVR capture preempts the viewer's connection -> transitions to LOST.
            val recorderOwner = Any()
            assertTrue(capacity.record(recorderOwner, quota))
            assertEquals(SlotLeaseState.LOST, slot.capacityLeaseState())
            assertFalse(slot.ownsCapacityLease())

            // Stopping the slot clears the lease requirement -> returns to UNMETERED.
            slot.stop()
            assertEquals(SlotLeaseState.UNMETERED, slot.capacityLeaseState())
            assertTrue(slot.ownsCapacityLease())
        } finally {
            desktopEngine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun optInLiveDispatcharr_playbackAndRetune_reportsTuneTimingBreakdown() = runBlocking {
        val baseUrl = System.getenv("DIALBIRD_LIVE_DISPATCHARR_URL")?.trim()?.trimEnd('/').orEmpty()
        assumeTrue(
            "Opt-in live Dispatcharr playback test skipped (set DIALBIRD_LIVE_DISPATCHARR_URL to enable)",
            baseUrl.isNotEmpty(),
        )
        LibMpvNative.apiForTest = null
        assumeTrue(
            "Bundled native libmpv library is required for live Dispatcharr playback test",
            LibMpvNative.isAvailable(),
        )

        val tempDir = Files.createTempDirectory("dialbird-live-dispatcharr-").toFile()
        val cfg = DispatcharrConfig(baseUrl = baseUrl)
        val secrets = SourceSecrets(dispatcharrUrl = baseUrl)
        val source = PlaylistSourceEntity(
            id = "live-dispatcharr-optin",
            name = "Live Dispatcharr",
            sourceType = "DISPATCHARR",
            classificationMode = "CURATED_PASSTHROUGH",
            includeUnmatchedGroups = true,
            maxConnections = 0,
        )
        val engine = LibMpvPlaybackEngine(
            paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
            audioEndpointMonitor = null,
        )
        try {
            StreamUrlResolver.updateActiveConfiguredSecrets(listOf(secrets))
            val playlistBytes = withTimeout(15_000L) {
                DispatcharrClient().fetchPlaylistBytesAsync(cfg)
            }
            val channels = mutableListOf<ChannelEntity>()
            DispatcharrIngest.parsePlaylistAsync(
                Buffer().write(playlistBytes),
                cfg,
                UrlRedactionContext(source.id),
                true,
            ) { candidate ->
                channels.add(SmartChannelMapper.mapDispatcharrCandidate(source, candidate))
            }
            assertTrue("Expected at least 1 Dispatcharr channel in live lineup", channels.isNotEmpty())

            val requestedNumbers = System.getenv("DIALBIRD_LIVE_DISPATCHARR_CHANNELS")
                ?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull() }
                .orEmpty()
            val selectedChannels = if (requestedNumbers.isNotEmpty()) {
                requestedNumbers.mapNotNull { num -> channels.firstOrNull { it.channelNumber == num } }.distinctBy { it.channelId }
            } else {
                channels.distinctBy { it.channelId }.take(2)
            }
            assertTrue("No matching Dispatcharr channels found for live tune test", selectedChannels.isNotEmpty())

            val slot = engine.acquireSlot(0)
            slot.setVolume(0f)
            engine.setSlotMute(0, true)
            val surface = engine.frameFlow(0)

            for ((index, channel) in selectedChannels.withIndex()) {
                val request = StreamUrlResolver.resolveLivePlayback(channel, source, secrets)
                val previousFrame = surface.value
                val startNs = System.nanoTime()
                slot.open(
                    request,
                    SlotPlaybackConfig(
                        channelId = channel.channelId,
                        isLive = true,
                        playWhenReady = true,
                        enableMediaSession = false,
                    ),
                )
                val readyState = withTimeoutOrNull(18_000L) {
                    engine.slots.first { map ->
                        val st = map[0]
                        st?.channelId == channel.channelId &&
                            st.status == SlotPlaybackStatus.READY &&
                            st.firstFrameRendered
                    }
                }
                val renderedFrame = withTimeoutOrNull(1_500L) {
                    surface.first { frame ->
                        frame != null && frame !== previousFrame && frame.width > 0 && frame.height > 0
                    }
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val timing = slot.tuneTimingBreakdown()
                val diag = slot.snapshotDiagnostics()
                println(
                    "LIVE_DISPATCHARR_TUNE step=${index + 1} channelNumber=${channel.channelNumber} " +
                        "elapsedMs=$elapsedMs muted=${engine.getSlotMute(0)} " +
                        "headersMs=${timing?.headersLatencyMs} firstPacketMs=${timing?.firstPacketLatencyMs} " +
                        "firstKeyframeMs=${timing?.firstKeyframeLatencyMs} firstDecodedMs=${timing?.firstDecodedLatencyMs} " +
                        "firstRenderedMs=${timing?.firstRenderedLatencyMs} " +
                        "video=${diag.videoWidth}x${diag.videoHeight} fps=${diag.frameRate}",
                )
                assertNotNull("Timed out waiting for READY + firstFrameRendered on channel ${channel.channelNumber}", readyState)
                assertNotNull("Expected rendered surface frame on channel ${channel.channelNumber}", renderedFrame)
                assertNotNull("Expected TuneTimingBreakdown on channel ${channel.channelNumber}", timing)
                assertTrue("Expected positive requestStartMs", timing!!.requestStartMs > 0L)
                assertNotNull("Expected responseHeadersMs to be recorded", timing.responseHeadersMs)
                assertNotNull("Expected firstPacketMs to be recorded", timing.firstPacketMs)
                assertNotNull("Expected firstKeyframeMs to be recorded", timing.firstKeyframeMs)
                assertNotNull("Expected firstDecodedFrameMs to be recorded", timing.firstDecodedFrameMs)
                assertNotNull("Expected firstRenderedFrameMs to be recorded", timing.firstRenderedFrameMs)
                assertTrue(timing.requestStartMs <= timing.responseHeadersMs!!)
                assertTrue(timing.responseHeadersMs!! <= timing.firstPacketMs!!)
                assertTrue(timing.firstPacketMs!! <= timing.firstKeyframeMs!!)
                assertTrue(timing.firstKeyframeMs!! <= timing.firstDecodedFrameMs!!)
                assertTrue(timing.firstDecodedFrameMs!! <= timing.firstRenderedFrameMs!!)
            }

            slot.stop()
            assertNull("TuneTimingBreakdown must clear after stop()", slot.tuneTimingBreakdown())
            engine.releaseSlot(0)
            assertNull("Surface frame should clear after stop + releaseSlot", surface.value)
        } finally {
            engine.shutdown()
            StreamUrlResolver.resetConfiguredSecretsForTest()
            tempDir.deleteRecursively()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
    }
}
