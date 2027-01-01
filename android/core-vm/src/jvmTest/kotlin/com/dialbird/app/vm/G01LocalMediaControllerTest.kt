package com.dialbird.app.vm

import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.localmedia.LocalMediaFingerprinter
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalMediaScanProgress
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.localmedia.LocalSkippedEntry
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.PickedLocalMediaRef
import com.dialbird.app.vm.localmedia.LocalMediaController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class G01LocalMediaControllerTest {

    private data class FakeFileSpec(
        val providerFileId: String = "",
        val relativePath: String,
        val fileName: String,
        val content: String = "",
        val isDirectory: Boolean = false,
        val modifiedEpochMs: Long = 100_000L,
        val mimeType: String = "",
        val accessible: Boolean = true,
        val inaccessibleReason: String = "",
    ) {
        fun toFsEntry(): LocalMediaFsEntry = LocalMediaFsEntry(
            providerFileId = providerFileId,
            relativePath = relativePath,
            fileName = fileName,
            isDirectory = isDirectory,
            sizeBytes = content.encodeToByteArray().size.toLong(),
            modifiedEpochMs = modifiedEpochMs,
            mimeType = mimeType,
            accessible = accessible,
            inaccessibleReason = inaccessibleReason,
        )
    }

    private data class MountedVolume(
        val volumeId: String,
        val displayName: String,
        val permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        val entries: List<FakeFileSpec> = emptyList(),
        val singleFile: FakeFileSpec? = null,
    )

    private class FakePlatformFs(
        override val deviceId: String = "dev-g01-vm",
    ) : LocalMediaPlatformFs {
        private val mounts = LinkedHashMap<String, MountedVolume>()
        val probeCalls = AtomicInteger(0)
        val enumerateCalls = AtomicInteger(0)
        var onBeforeBatch: (suspend (Int) -> Unit)? = null

        @Synchronized
        fun mountDirectory(
            accessRef: String,
            volumeId: String,
            displayName: String,
            entries: List<FakeFileSpec>,
            permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        ) {
            mounts[accessRef] = MountedVolume(
                volumeId = volumeId,
                displayName = displayName,
                permissionStatus = permissionStatus,
                entries = entries,
            )
        }

        @Synchronized
        fun mountSingleFile(
            accessRef: String,
            volumeId: String,
            entry: FakeFileSpec,
            permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        ) {
            mounts[accessRef] = MountedVolume(
                volumeId = volumeId,
                displayName = entry.fileName,
                permissionStatus = permissionStatus,
                singleFile = entry,
            )
        }

        @Synchronized
        fun unmount(accessRef: String) {
            mounts.remove(accessRef)
        }

        @Synchronized
        fun mountedEntries(accessRef: String): List<FakeFileSpec> = mounts[accessRef]?.entries.orEmpty()

        @Synchronized
        private fun getMount(accessRef: String): MountedVolume? = mounts[accessRef]

        override suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult {
            probeCalls.incrementAndGet()
            val m = getMount(platformAccessRef)
                ?: return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            return LocalRootProbeResult(
                permissionStatus = m.permissionStatus,
                volumeId = m.volumeId,
                displayName = m.displayName,
            )
        }

        override suspend fun enumerateDirectoryBatches(
            platformAccessRef: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            enumerateCalls.incrementAndGet()
            val m = getMount(platformAccessRef) ?: return
            val all = m.entries.map { it.toFsEntry() }
            val step = batchSize.coerceAtLeast(1)
            var batchIdx = 0
            var offset = 0
            while (offset < all.size) {
                onBeforeBatch?.invoke(batchIdx)
                val end = minOf(offset + step, all.size)
                onBatch(all.subList(offset, end))
                offset = end
                batchIdx++
            }
        }

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? =
            getMount(platformAccessRef)?.singleFile?.toFsEntry()

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String {
            val m = getMount(platformAccessRef) ?: return ""
            val normTarget = relativePath.trim().replace('\\', '/').trim('/')
            val spec = m.singleFile?.takeIf {
                (providerFileId.isNotBlank() && it.providerFileId == providerFileId) ||
                    it.relativePath.trim().replace('\\', '/').trim('/') == normTarget
            } ?: m.entries.firstOrNull {
                (providerFileId.isNotBlank() && it.providerFileId == providerFileId) ||
                    it.relativePath.trim().replace('\\', '/').trim('/') == normTarget
            } ?: return ""
            val bytes = spec.content.encodeToByteArray()
            return LocalMediaFingerprinter.buildFingerprint(
                sizeBytes = bytes.size.toLong(),
                headBytes = bytes,
                tailBytes = bytes,
            )
        }

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? {
            val m = getMount(rootAccessRef) ?: return null
            if (m.permissionStatus != LocalPermissionStatus.GRANTED) return null
            return if (m.singleFile != null) rootAccessRef else "$rootAccessRef/${asset.relativePath}"
        }
    }

    private class FakeLocalMediaPlatform(
        override val platformFs: FakePlatformFs,
        override val supportsFolderPicker: Boolean = true,
        override val supportsSingleFilePicker: Boolean = true,
        var pickedFolder: PickedLocalMediaRef? = null,
        var pickedSingleFile: PickedLocalMediaRef? = null,
    ) : LocalMediaPlatform {
        override suspend fun pickFolder(): PickedLocalMediaRef? = pickedFolder
        override suspend fun pickSingleFile(): PickedLocalMediaRef? = pickedSingleFile
    }

    @Test
    fun signedOutSingleFileOpen_doesNotImportSiblings_andWritesOnlyLocalProgress() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("g01-single-io")
        val scope = CoroutineScope(SupervisorJob() + ioDisp)
        val clock = AtomicLong(1_767_000_000_000L)
        val fs = FakePlatformFs()
        val singleRef = "file:///local/solo/Feature.mkv"
        fs.mountSingleFile(
            accessRef = singleRef,
            volumeId = "VOL-SOLO-1",
            entry = FakeFileSpec(
                providerFileId = "solo-1",
                relativePath = "Feature.mkv",
                fileName = "Feature.mkv",
                content = "solo-feature-mkv-bytes",
            ),
        )
        // Sibling files in parent directory must NEVER be enumerated by openSingleFile.
        fs.mountDirectory(
            accessRef = "file:///local/solo",
            volumeId = "VOL-SOLO-1",
            displayName = "SoloDir",
            entries = listOf(
                FakeFileSpec(relativePath = "Feature.mkv", fileName = "Feature.mkv", content = "solo-feature-mkv-bytes"),
                FakeFileSpec(relativePath = "SecretSibling.mkv", fileName = "SecretSibling.mkv", content = "sibling-bytes"),
            ),
        )
        val controller = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = FakeLocalMediaPlatform(fs),
            ioDispatcher = ioDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            val openReq = controller.openSingleFile(
                platformAccessRef = singleRef,
                displayName = "Solo Feature",
                profileId = UserProfileEntity.DEFAULT_ID,
            )
            assertNotNull(openReq, "Expected signed-out single file open to succeed")
            assertEquals(0, fs.enumerateCalls.get(), "openSingleFile must never enumerate parent directory")
            assertEquals(1, controller.state.value.roots.size)
            assertEquals(LocalMediaRootEntity.SCOPE_SINGLE_FILE, controller.state.value.roots.single().scope)
            assertEquals(1, controller.state.value.editions.size)
            assertEquals("Feature", openReq.title)

            controller.recordConfirmedLocalProgress(
                profileId = UserProfileEntity.DEFAULT_ID,
                editionId = openReq.editionId,
                partAssetId = openReq.partAssetIds.single(),
                confirmedPartPositionMs = 420_000L,
                knownTitlePositionMs = 420_000L,
                durationMs = 5_400_000L,
            )

            assertEquals(420_000L, controller.state.value.editions.single().progress?.confirmedPartPositionMs)
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty(), "Zero Plex/Jellyfin outbox writes permitted")
            assertTrue(db.playbackProgressDao().getAllAcrossProfiles().isEmpty(), "Zero remote playback_progress writes permitted")
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = { controller.onCleared() })
            } finally {
                ioDisp.close()
                ioExec.shutdownNow()
            }
        }
    }

    @Test
    fun addLibraryRootAndScan_cancelableBatchScan_reportsLiveProgressSkippedEntriesAndPreservesPartial() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("g01-scan-io")
        val scope = CoroutineScope(SupervisorJob() + ioDisp)
        val clock = AtomicLong(1_767_000_100_000L)
        val fs = FakePlatformFs()
        val dirRef = "file:///local/movies"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-MOVIES-1",
            displayName = "Movies Folder",
            entries = listOf(
                FakeFileSpec(
                    relativePath = "LockedSubdir",
                    fileName = "LockedSubdir",
                    isDirectory = true,
                    accessible = false,
                    inaccessibleReason = "Permission denied",
                ),
                FakeFileSpec(providerFileId = "v1", relativePath = "A/Film1.mkv", fileName = "Film1.mkv", content = "film-1-bytes"),
                FakeFileSpec(providerFileId = "v2", relativePath = "B/Film2.mkv", fileName = "Film2.mkv", content = "film-2-bytes"),
                FakeFileSpec(providerFileId = "v3", relativePath = "C/Film3.mkv", fileName = "Film3.mkv", content = "film-3-bytes"),
            ),
        )
        val controller = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = FakeLocalMediaPlatform(fs),
            ioDispatcher = ioDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            // Complete scan first and verify skipped entry reporting.
            val root = controller.addLibraryRootAndScan(
                platformAccessRef = dirRef,
                displayName = "Movies Folder",
                profileId = UserProfileEntity.DEFAULT_ID,
                batchSize = 2,
            )
            val completedScan = controller.state.value.lastCompletedScan
            assertNotNull(completedScan)
            assertTrue(completedScan.completed)
            assertFalse(completedScan.isCanceled)
            assertEquals(3, completedScan.videoCount)
            assertEquals(1, completedScan.skippedCount)
            assertEquals(listOf(LocalSkippedEntry("LockedSubdir", "Permission denied")), completedScan.skippedEntries)
            assertEquals(3, controller.state.value.editions.size)

            // Now add a new file in batch 1 and pause before batch 2 so we can cancel mid-scan.
            fs.mountDirectory(
                accessRef = dirRef,
                volumeId = "VOL-MOVIES-1",
                displayName = "Movies Folder",
                entries = listOf(
                    FakeFileSpec(providerFileId = "v0", relativePath = "A/Film0New.mkv", fileName = "Film0New.mkv", content = "film-0-new"),
                    FakeFileSpec(providerFileId = "v1", relativePath = "A/Film1.mkv", fileName = "Film1.mkv", content = "film-1-bytes"),
                    FakeFileSpec(providerFileId = "v2", relativePath = "B/Film2.mkv", fileName = "Film2.mkv", content = "film-2-bytes"),
                    FakeFileSpec(providerFileId = "v3", relativePath = "C/Film3.mkv", fileName = "Film3.mkv", content = "film-3-bytes"),
                ),
            )

            val reachedBatch2 = CompletableDeferred<Unit>()
            val holdBatch2 = CompletableDeferred<Unit>()
            fs.onBeforeBatch = { batchIdx ->
                if (batchIdx == 1) {
                    reachedBatch2.complete(Unit)
                    holdBatch2.await()
                }
            }

            val observedActiveScans = CopyOnWriteArrayList<LocalMediaScanProgress>()
            val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                controller.state.collect { st ->
                    st.activeScan?.let { observedActiveScans.add(it) }
                }
            }

            val scanJob = controller.startScanRoot(
                rootId = root.rootId,
                profileId = UserProfileEntity.DEFAULT_ID,
                batchSize = 2,
            )
            withTimeout(5_000L) { reachedBatch2.await() }
            withTimeout(5_000L) {
                controller.state.first { (it.activeScan?.scannedCount ?: 0) >= 2 }
            }
            yield()
            controller.cancelActiveScan()
            scanJob.join()
            collectorJob.cancel()

            assertTrue(observedActiveScans.any { it.isRunning && it.scannedCount >= 2 }, "Expected live activeScan updates")
            assertNull(controller.state.value.activeScan)
            val canceledScan = controller.state.value.lastCompletedScan
            assertNotNull(canceledScan)
            assertTrue(canceledScan.isCanceled)
            assertFalse(canceledScan.completed)

            // Batch 1 partial item persisted AND unscanned existing items (Film2, Film3) stay AVAILABLE.
            val titles = controller.state.value.editions.map { it.edition.title }.toSet()
            assertTrue("Film0New" in titles, "Expected partial batch 1 video to be published")
            assertTrue("Film3" in titles, "Unscanned existing item must remain present")
            assertTrue(
                controller.state.value.editions.all { it.edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AVAILABLE },
                "Canceled scan must not falsely mark unscanned items MISSING",
            )
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = { controller.onCleared() })
            } finally {
                ioDisp.close()
                ioExec.shutdownNow()
            }
        }
    }

    @Test
    fun disconnectUnrelatedVolumeRejected_andOriginalDriveReconnectPreservesResume() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("g01-reconnect-io")
        val scope = CoroutineScope(SupervisorJob() + ioDisp)
        val clock = AtomicLong(1_767_000_200_000L)
        val fs = FakePlatformFs()
        val origBytes = "original-travel-drive-movie-content-001"
        fs.mountDirectory(
            accessRef = "E:/Movies",
            volumeId = "VOL-TRAVEL-ORIG",
            displayName = "Travel SSD",
            entries = listOf(
                FakeFileSpec(relativePath = "Arrival.mkv", fileName = "Arrival.mkv", content = origBytes),
            ),
        )
        val controller = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = FakeLocalMediaPlatform(fs),
            ioDispatcher = ioDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            val root = controller.addLibraryRootAndScan("E:/Movies", "Travel SSD", UserProfileEntity.DEFAULT_ID)
            val initialEdition = controller.state.value.editions.single()
            controller.recordConfirmedLocalProgress(
                profileId = UserProfileEntity.DEFAULT_ID,
                editionId = initialEdition.edition.editionId,
                partAssetId = initialEdition.parts.single().assetId,
                confirmedPartPositionMs = 1_520_000L,
                durationMs = 6_720_000L,
            )

            // Disconnect drive mid-use -> buildOpenRequest refuses cleanly and marks DISCONNECTED while preserving resume.
            fs.unmount("E:/Movies")
            assertNull(controller.buildOpenRequest(UserProfileEntity.DEFAULT_ID, initialEdition.edition.editionId))
            assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, controller.state.value.roots.single().permissionStatus)
            assertNotNull(controller.state.value.errorMessage)
            assertEquals(1_520_000L, controller.state.value.editions.single().progress?.confirmedPartPositionMs)

            // Insert unrelated drive at SAME drive letter E:/Movies with decoy Arrival.mkv -> MUST reject!
            fs.mountDirectory(
                accessRef = "E:/Movies",
                volumeId = "VOL-UNRELATED-99",
                displayName = "Other USB",
                entries = listOf(
                    FakeFileSpec(relativePath = "Arrival.mkv", fileName = "Arrival.mkv", content = "completely-different-decoy-video"),
                ),
            )
            val rejected = controller.reconnectRoot(
                rootId = root.rootId,
                newPlatformAccessRef = "E:/Movies",
                profileId = UserProfileEntity.DEFAULT_ID,
            )
            assertFalse(rejected, "Unrelated volume on same drive letter must be rejected")
            assertTrue(
                controller.state.value.errorMessage.orEmpty().contains("Unrelated", ignoreCase = true),
                "Expected clear unrelated-volume error, got: ${controller.state.value.errorMessage}",
            )
            assertNull(controller.buildOpenRequest(UserProfileEntity.DEFAULT_ID, initialEdition.edition.editionId))
            assertEquals(1_520_000L, controller.state.value.editions.single().progress?.confirmedPartPositionMs)

            // Reconnect ORIGINAL drive on new mount letter F:/Movies -> succeeds & preserves editionId + resume!
            fs.mountDirectory(
                accessRef = "F:/Movies",
                volumeId = "VOL-TRAVEL-ORIG",
                displayName = "Travel SSD",
                entries = listOf(
                    FakeFileSpec(relativePath = "Arrival.mkv", fileName = "Arrival.mkv", content = origBytes),
                ),
            )
            val reconnected = controller.reconnectRoot(
                rootId = root.rootId,
                newPlatformAccessRef = "F:/Movies",
                profileId = UserProfileEntity.DEFAULT_ID,
            )
            assertTrue(reconnected, "Original volume on new mount path must reconnect cleanly")
            assertNull(controller.state.value.errorMessage)
            assertEquals(LocalMediaRootEntity.STATUS_GRANTED, controller.state.value.roots.single().permissionStatus)

            val reopened = controller.buildOpenRequest(UserProfileEntity.DEFAULT_ID, initialEdition.edition.editionId)
            assertNotNull(reopened)
            assertEquals(1_520_000L, reopened.resumePartPositionMs)
            assertTrue(reopened.partAccessRefs.single().startsWith("F:/Movies/"))
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = { controller.onCleared() })
            } finally {
                ioDisp.close()
                ioExec.shutdownNow()
            }
        }
    }

    @Test
    fun profileSwitch_invalidatesInFlightRefreshAndIsolatesProgress() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, baseIoDisp) = newDaemonSingleThreadDispatcher("g01-profile-io")
        val blockNextDispatch = AtomicBoolean(false)
        val pausedTask = CompletableDeferred<Runnable>()
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (blockNextDispatch.compareAndSet(true, false)) {
                    pausedTask.complete(block)
                } else {
                    baseIoDisp.dispatch(context, block)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + baseIoDisp)
        val clock = AtomicLong(1_767_000_300_000L)
        val fs = FakePlatformFs()
        fs.mountDirectory(
            accessRef = "file:///local/shared",
            volumeId = "VOL-SHARED-1",
            displayName = "Shared Drive",
            entries = listOf(
                FakeFileSpec(providerFileId = "sh-1", relativePath = "Movie.mkv", fileName = "Movie.mkv", content = "shared-movie-bytes"),
            ),
        )
        val controller = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = FakeLocalMediaPlatform(fs),
            ioDispatcher = gatedIo,
            nowMs = { clock.incrementAndGet() },
            initialProfileId = "profile-a",
        )
        try {
            controller.addLibraryRootAndScan("file:///local/shared", "Shared Drive", "profile-a")
            val ed = controller.state.value.editions.single()
            controller.recordConfirmedLocalProgress(
                profileId = "profile-a",
                editionId = ed.edition.editionId,
                partAssetId = ed.parts.single().assetId,
                confirmedPartPositionMs = 900_000L,
                durationMs = 3_600_000L,
            )
            controller.recordConfirmedLocalProgress(
                profileId = "profile-b",
                editionId = ed.edition.editionId,
                partAssetId = ed.parts.single().assetId,
                confirmedPartPositionMs = 120_000L,
                durationMs = 3_600_000L,
            )
            assertEquals(900_000L, controller.state.value.editions.single().progress?.confirmedPartPositionMs)

            // Pause an in-flight refresh for profile-a before switching to profile-b.
            blockNextDispatch.set(true)
            val staleRefreshJob = launch {
                controller.refresh("profile-a")
            }
            val trappedRunnable = withTimeout(5_000L) { pausedTask.await() }

            // Switch to profile-b while profile-a's refresh is stuck in flight.
            controller.onProfileChanged("profile-b")
            withTimeout(5_000L) {
                controller.state.first { st ->
                    st.editions.singleOrNull()?.progress?.profileId == "profile-b" &&
                        st.editions.singleOrNull()?.progress?.confirmedPartPositionMs == 120_000L
                }
            }

            // Now release the stale profile-a refresh and verify it CANNOT overwrite profile-b's state!
            baseIoDisp.dispatch(kotlin.coroutines.EmptyCoroutineContext, trappedRunnable)
            staleRefreshJob.join()

            assertEquals("profile-b", controller.activeProfileId)
            val currentProgress = controller.state.value.editions.single().progress
            assertNotNull(currentProgress)
            assertEquals("profile-b", currentProgress.profileId)
            assertEquals(120_000L, currentProgress.confirmedPartPositionMs)
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = { controller.onCleared() })
            } finally {
                baseIoDisp.close()
                ioExec.shutdownNow()
            }
        }
    }

    @Test
    fun forgetRoot_removesCatalogOnly_preservesFiles_andTvOsWithoutPickerSurfacesCapabilityFlag() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("g01-forget-io")
        val scope = CoroutineScope(SupervisorJob() + ioDisp)
        val clock = AtomicLong(1_767_000_400_000L)
        val fs = FakePlatformFs()
        val dirRef = "file:///local/keepfiles"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-KEEP-1",
            displayName = "Keep Files",
            entries = listOf(
                FakeFileSpec(providerFileId = "k1", relativePath = "Film.mkv", fileName = "Film.mkv", content = "film-content"),
                FakeFileSpec(providerFileId = "k2", relativePath = "Film.en.srt", fileName = "Film.en.srt", content = "1\n00:00:01,000 --> 00:00:02,000\nHi"),
            ),
        )
        val tvPlatform = FakeLocalMediaPlatform(
            platformFs = fs,
            supportsFolderPicker = false,
            supportsSingleFilePicker = false,
        )
        val controller = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = tvPlatform,
            ioDispatcher = ioDisp,
            nowMs = { clock.incrementAndGet() },
        )
        try {
            assertFalse(controller.state.value.supportsFolderPicker, "tvOS capability flag must expose false")
            assertFalse(controller.state.value.supportsSingleFilePicker)
            assertNull(controller.pickAndAddLibraryRootAndScan(UserProfileEntity.DEFAULT_ID))
            assertNotNull(controller.state.value.errorMessage)

            val root = controller.addLibraryRootAndScan(dirRef, "Keep Files", UserProfileEntity.DEFAULT_ID)
            assertEquals(1, controller.state.value.editions.size)

            val probesBeforeForget = fs.probeCalls.get()
            val enumsBeforeForget = fs.enumerateCalls.get()

            controller.forgetRoot(root.rootId, UserProfileEntity.DEFAULT_ID)

            assertTrue(controller.state.value.roots.isEmpty())
            assertTrue(controller.state.value.editions.isEmpty())
            assertEquals(probesBeforeForget, fs.probeCalls.get(), "forgetRoot must never touch underlying storage")
            assertEquals(enumsBeforeForget, fs.enumerateCalls.get(), "forgetRoot must never enumerate storage")
            assertEquals(2, fs.mountedEntries(dirRef).size, "Underlying user files must remain untouched")
            assertTrue(db.plexOfflineProgressOutboxDao().getPending().isEmpty())
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = { controller.onCleared() })
            } finally {
                ioDisp.close()
                ioExec.shutdownNow()
            }
        }
    }

    @Test
    fun overlappingSameProfileRefresh_publishesCompletedSnapshotInsteadOfReturningEmptyState() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val (ioExec, baseIoDisp) = newDaemonSingleThreadDispatcher("g01-overlap-refresh-io")
        val blockSecondDispatch = AtomicBoolean(false)
        val pausedSecondTask = CompletableDeferred<Runnable>()
        val scope = CoroutineScope(SupervisorJob() + baseIoDisp)
        val clock = AtomicLong(1_767_000_500_000L)
        val fs = FakePlatformFs()
        fs.mountDirectory(
            accessRef = "file:///local/overlap",
            volumeId = "VOL-OVERLAP-1",
            displayName = "Overlap",
            entries = listOf(
                FakeFileSpec(providerFileId = "o1", relativePath = "Cinema Classic (2024).mkv", fileName = "Cinema Classic (2024).mkv", content = "video"),
            ),
        )
        val platform = FakeLocalMediaPlatform(platformFs = fs)
        val writer = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = platform,
            ioDispatcher = baseIoDisp,
            nowMs = { clock.incrementAndGet() },
            initialProfileId = UserProfileEntity.DEFAULT_ID,
        )
        val genIoCount = AtomicInteger(0)
        val pausedFirstTask = CompletableDeferred<Runnable>()
        val dualGatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                val idx = genIoCount.incrementAndGet()
                when {
                    idx == 1 -> pausedFirstTask.complete(block)
                    blockSecondDispatch.compareAndSet(true, false) -> pausedSecondTask.complete(block)
                    else -> baseIoDisp.dispatch(context, block)
                }
            }
        }
        val controlledReader = LocalMediaController(
            parent = scope,
            dbProvider = { db },
            platform = platform,
            ioDispatcher = dualGatedIo,
            nowMs = { clock.incrementAndGet() },
            initialProfileId = UserProfileEntity.DEFAULT_ID,
        )
        try {
            writer.addLibraryRootAndScan("file:///local/overlap", "Overlap", UserProfileEntity.DEFAULT_ID)
            assertEquals(1, writer.state.value.editions.size)
            assertTrue(controlledReader.state.value.editions.isEmpty())

            // C-H7: Deterministically hold gen=2's IO task BEFORE gen=1 completes, then prove gen=1
            // publishes its loaded snapshot WHILE gen=2 is still blocked in IO!
            val firstJob = launch { controlledReader.refresh(UserProfileEntity.DEFAULT_ID) }
            val heldGen1 = withTimeout(5_000L) { pausedFirstTask.await() }

            blockSecondDispatch.set(true)
            controlledReader.onProfileChanged(UserProfileEntity.DEFAULT_ID)
            val heldGen2 = withTimeout(5_000L) { pausedSecondTask.await() }
            assertTrue(controlledReader.state.value.editions.isEmpty(), "Neither refresh has completed yet")

            // Release ONLY gen=1 while gen=2 remains paused in IO.
            baseIoDisp.dispatch(kotlin.coroutines.EmptyCoroutineContext, heldGen1)
            firstJob.join()

            assertEquals(
                1,
                controlledReader.state.value.editions.size,
                "gen=1 MUST publish loaded editions WHILE newer same-profile gen=2 is still blocked in IO",
            )

            // Add a second edition and release gen=2 -> monotonicity allows gen=2 (2 > 1) to publish 2 editions.
            fs.mountDirectory(
                accessRef = "file:///local/overlap2",
                volumeId = "VOL-OVERLAP-2",
                displayName = "Overlap2",
                entries = listOf(
                    FakeFileSpec(providerFileId = "o2", relativePath = "Encore Feature (2025).mkv", fileName = "Encore Feature (2025).mkv", content = "video"),
                ),
            )
            writer.addLibraryRootAndScan("file:///local/overlap2", "Overlap2", UserProfileEntity.DEFAULT_ID)
            baseIoDisp.dispatch(kotlin.coroutines.EmptyCoroutineContext, heldGen2)
            withTimeout(5_000L) {
                while (controlledReader.state.value.editions.size != 2) delay(10L)
            }
            assertEquals(2, controlledReader.state.value.editions.size)
        } finally {
            try {
                closeDatabaseAfterWork(scope = scope, db = db, onBeforeJoin = {
                    controlledReader.onCleared()
                    writer.onCleared()
                })
            } finally {
                baseIoDisp.close()
                ioExec.shutdownNow()
            }
        }
    }
}
