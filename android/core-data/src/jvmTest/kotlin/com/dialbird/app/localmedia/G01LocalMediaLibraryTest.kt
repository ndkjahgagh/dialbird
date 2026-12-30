package com.dialbird.app.localmedia

import androidx.room.useReaderConnection
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.UserProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class G01LocalMediaLibraryTest {
    private val db: DialbirdDatabase = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val clockMs = AtomicLong(1_767_000_000_000L)
    private fun nextClock(): Long = clockMs.incrementAndGet()

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun countPlexOutboxRows(): Long = db.useReaderConnection { transactor ->
        transactor.usePrepared("SELECT COUNT(*) FROM plex_offline_progress_outbox") { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }
    }

    private suspend fun countRemotePlaybackProgressRows(): Long = db.useReaderConnection { transactor ->
        transactor.usePrepared("SELECT COUNT(*) FROM playback_progress") { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }
    }

    @Test
    fun scenario01_signedOutSingleFileOpenWithoutSiblingImport_andDirectoryExternalSubtitles() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-signed-out")
        val singleRef = "file:///media/single/SoloFeature.mkv"
        fs.mountSingleFile(
            accessRef = singleRef,
            volumeId = "VOL-LOCAL-1",
            entry = FakeFileSpec(
                providerFileId = "doc-solo-1",
                relativePath = "SoloFeature.mkv",
                fileName = "SoloFeature.mkv",
                content = "solo-mkv-header-and-tail-bytes-001",
                modifiedEpochMs = 100_000L,
            ),
        )
        // Place siblings at the same parent directory in the fake FS to prove openSingleFile never enumerates them.
        fs.mountDirectory(
            accessRef = "file:///media/single",
            volumeId = "VOL-LOCAL-1",
            displayName = "SingleParent",
            entries = listOf(
                FakeFileSpec(relativePath = "SoloFeature.mkv", fileName = "SoloFeature.mkv", content = "solo-mkv-header-and-tail-bytes-001"),
                FakeFileSpec(relativePath = "UnrelatedSibling.mkv", fileName = "UnrelatedSibling.mkv", content = "sibling-movie-bytes"),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val openedSingle = repo.openSingleFile(platformAccessRef = singleRef, displayName = "Solo Feature")
        assertNotNull("Expected single MKV to open signed out", openedSingle)
        assertEquals(0, fs.enumerateCalls.get())
        assertEquals(LocalMediaRootEntity.SCOPE_SINGLE_FILE, openedSingle!!.root.scope)
        assertEquals(1, openedSingle.parts.size)
        assertEquals("SoloFeature.mkv", openedSingle.parts.single().fileName)
        assertEquals(1, db.localMediaDao().getAssetsForRoot(openedSingle.root.rootId).size)

        // Now register a directory root containing an MKV with two external subtitle languages.
        val dirRef = "file:///media/movies"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-LOCAL-1",
            displayName = "Movies",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "doc-movie-1",
                    relativePath = "SciFi/Movie.mkv",
                    fileName = "Movie.mkv",
                    content = "movie-primary-video-stream-payload",
                ),
                FakeFileSpec(
                    providerFileId = "doc-sub-fr",
                    relativePath = "SciFi/Movie.fr.forced.srt",
                    fileName = "Movie.fr.forced.srt",
                    content = "1\n00:00:01,000 --> 00:00:03,000\nBonjour",
                ),
                FakeFileSpec(
                    providerFileId = "doc-sub-en",
                    relativePath = "SciFi/Movie.en.sdh.vtt",
                    fileName = "Movie.en.sdh.vtt",
                    content = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n[Music playing]",
                ),
            ),
        )

        val dirRoot = repo.addLibraryRoot(platformAccessRef = dirRef, displayName = "Movies")
        val progress = repo.scanRoot(dirRoot.rootId)
        assertTrue(progress.completed)
        assertEquals(1, progress.videoCount)
        assertEquals(2, progress.subtitleCount)

        val editions = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        val movieDetails = editions.firstOrNull { it.root.rootId == dirRoot.rootId }
        assertNotNull(movieDetails)
        assertEquals(2, movieDetails!!.tracks.size)
        val frTrack = movieDetails.tracks.firstOrNull { it.language == "fr" }
        val enTrack = movieDetails.tracks.firstOrNull { it.language == "en" }
        assertNotNull(frTrack)
        assertNotNull(enTrack)
        assertTrue(frTrack!!.isForced)
        assertFalse(frTrack.isSdh)
        assertFalse(frTrack.isAmbiguous)
        assertTrue(enTrack!!.isSdh)
        assertFalse(enTrack.isForced)
        assertFalse(enTrack.isAmbiguous)

        val openReq = repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, movieDetails.edition.editionId)
        assertNotNull(openReq)
        assertEquals(2, openReq!!.externalSubtitles.size)
        assertEquals(0L, countPlexOutboxRows())
    }

    @Test
    fun scenario02_saveProgress_close_renameMkv_rescan_preservesEditionIdAndResumePosition() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-rename")
        val dirRef = "E:/Movies"
        val videoBytes = "deterministic-unique-mkv-bytes-for-rename-test-998877"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-RENAME-01",
            displayName = "USB Movies",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "", // Test pure fingerprint reconciliation without providerFileId!
                    relativePath = "Classic/OriginalTitle.mkv",
                    fileName = "OriginalTitle.mkv",
                    content = videoBytes,
                    modifiedEpochMs = 200_000L,
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "USB Movies")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val before = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        val originalEditionId = before.edition.editionId
        val originalAssetId = before.parts.single().assetId

        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = originalEditionId,
            partAssetId = originalAssetId,
            confirmedPartPositionMs = 1_450_000L,
            knownTitlePositionMs = 1_450_000L,
            durationMs = 6_720_000L,
            completed = false,
        )

        // Rename the file on disk (same content bytes/fingerprint, new path and filename).
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-RENAME-01",
            displayName = "USB Movies",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "",
                    relativePath = "Classic/RenamedTitle.mkv",
                    fileName = "RenamedTitle.mkv",
                    content = videoBytes,
                    modifiedEpochMs = 205_000L,
                ),
            ),
        )

        val rescan = repo.scanRoot(root.rootId)
        assertTrue(rescan.completed)

        val afterList = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        assertEquals(1, afterList.size)
        val after = afterList.single()
        assertEquals("Expected editionId to survive rename", originalEditionId, after.edition.editionId)
        assertEquals("Expected assetId to survive rename", originalAssetId, after.parts.single().assetId)
        assertEquals("RenamedTitle.mkv", after.parts.single().fileName)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, after.edition.availabilityStatus)
        assertEquals(1_450_000L, after.progress?.confirmedPartPositionMs)

        val openReq = repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, originalEditionId)
        assertNotNull(openReq)
        assertEquals(originalAssetId, openReq!!.resumePartAssetId)
        assertEquals(1_450_000L, openReq.resumePartPositionMs)
        assertEquals(0L, countPlexOutboxRows())
        assertEquals(0L, countRemotePlaybackProgressRows())
    }

    @Test
    fun scenarios03_04_05_driveRemoval_unrelatedDriveSameLetter_originalDriveReconnect() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-usb")
        val drivePath = "E:/Library"
        val origContent = "original-usb-drive-movie-content-12345"
        fs.mountDirectory(
            accessRef = drivePath,
            volumeId = "VOL-USB-ORIGINAL",
            displayName = "Travel SSD",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "",
                    relativePath = "Feature.mkv",
                    fileName = "Feature.mkv",
                    content = origContent,
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(drivePath, "Travel SSD")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val initial = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        val editionId = initial.edition.editionId
        val assetId = initial.parts.single().assetId
        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = editionId,
            partAssetId = assetId,
            confirmedPartPositionMs = 2_310_000L,
            durationMs = 5_400_000L,
        )

        // Scenario 3: Mid-play drive removal -> DISCONNECTED, editions & progress preserved.
        fs.unmount(drivePath)
        val disconnectedScan = repo.scanRoot(root.rootId)
        assertFalse(disconnectedScan.completed)
        assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, repo.getRoot(root.rootId)?.permissionStatus)

        val whileDisconnected = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, whileDisconnected.edition.availabilityStatus)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, whileDisconnected.parts.single().availabilityStatus)
        assertEquals(2_310_000L, whileDisconnected.progress?.confirmedPartPositionMs)
        assertNull("Disconnected edition must not open", repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, editionId))

        // Scenario 4: Unrelated drive inserted on SAME drive letter (E:/Library) with a decoy Feature.mkv!
        fs.mountDirectory(
            accessRef = drivePath,
            volumeId = "VOL-USB-UNRELATED",
            displayName = "Other Drive",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "",
                    relativePath = "Feature.mkv",
                    fileName = "Feature.mkv",
                    content = "completely-different-unrelated-video-content",
                ),
            ),
        )
        val wrongDriveScan = repo.scanRoot(root.rootId)
        assertFalse("Unrelated volume must not complete scan", wrongDriveScan.completed)
        assertNotNull(wrongDriveScan.errorMessage)
        assertEquals("VOL-USB-ORIGINAL", repo.getRoot(root.rootId)?.volumeId)
        assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, repo.getRoot(root.rootId)?.permissionStatus)

        val rejectedReconnect = repo.reconnectRoot(root.rootId, drivePath)
        assertNull("reconnectRoot must reject unrelated volumeId", rejectedReconnect)
        assertNull("buildOpenRequest must refuse to open wrong drive", repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, editionId))

        val afterWrongDrive = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, afterWrongDrive.edition.availabilityStatus)
        assertEquals(2_310_000L, afterWrongDrive.progress?.confirmedPartPositionMs)
        assertEquals(
            LocalMediaFingerprinter.buildFingerprint(origContent.length.toLong(), origContent.encodeToByteArray(), origContent.encodeToByteArray()),
            afterWrongDrive.parts.single().contentFingerprint,
        )

        // Scenario 5: Reconnect original drive (even on a new mount letter F:/Library) with matching volumeId!
        val remountedPath = "F:/Library"
        fs.mountDirectory(
            accessRef = remountedPath,
            volumeId = "VOL-USB-ORIGINAL",
            displayName = "Travel SSD",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "",
                    relativePath = "Feature.mkv",
                    fileName = "Feature.mkv",
                    content = origContent,
                ),
            ),
        )
        val reconnected = repo.reconnectRoot(root.rootId, remountedPath)
        assertNotNull("Matching volumeId must reconnect cleanly", reconnected)
        assertEquals(LocalMediaRootEntity.STATUS_GRANTED, reconnected!!.permissionStatus)
        assertEquals(remountedPath, reconnected.platformAccessRef)

        val afterReconnect = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        assertEquals(editionId, afterReconnect.edition.editionId)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, afterReconnect.edition.availabilityStatus)
        assertEquals(2_310_000L, afterReconnect.progress?.confirmedPartPositionMs)

        val reopened = repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, editionId)
        assertNotNull(reopened)
        assertEquals(assetId, reopened!!.resumePartAssetId)
        assertEquals(2_310_000L, reopened.resumePartPositionMs)
        assertTrue(reopened.partAccessRefs.single().startsWith(remountedPath))
        assertEquals(0L, countPlexOutboxRows())
    }

    @Test
    fun scenario06_duplicateNameAndFingerprintAmbiguity_markedAmbiguousWithoutSilentSubstitution() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-ambig")
        val dirRef = "file:///media/ambig"
        val sharedBytes = "identical-movie-content-duplicated-across-copies"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-AMBIG",
            displayName = "AmbiguousRoot",
            entries = listOf(
                FakeFileSpec(
                    providerFileId = "",
                    relativePath = "Original/Film.mkv",
                    fileName = "Film.mkv",
                    content = sharedBytes,
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "AmbiguousRoot")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val orig = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        val origEditionId = orig.edition.editionId
        val origAssetId = orig.parts.single().assetId
        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = origEditionId,
            partAssetId = origAssetId,
            confirmedPartPositionMs = 500_000L,
            durationMs = 3_600_000L,
        )

        // Original path disappears; TWO files share the same filename AND fingerprint without unique providerFileId,
        // plus two duplicate-name files in the same directory.
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-AMBIG",
            displayName = "AmbiguousRoot",
            entries = listOf(
                FakeFileSpec(providerFileId = "", relativePath = "CopyA/Film.mkv", fileName = "Film.mkv", content = sharedBytes),
                FakeFileSpec(providerFileId = "", relativePath = "CopyB/Film.mkv", fileName = "Film.mkv", content = sharedBytes),
                FakeFileSpec(providerFileId = "", relativePath = "SameDir/Dup.mkv", fileName = "Dup.mkv", content = "dup-1-bytes"),
                FakeFileSpec(providerFileId = "", relativePath = "SameDir/Dup.mkv", fileName = "Dup.mkv", content = "dup-2-bytes"),
            ),
        )

        val scan = repo.scanRoot(root.rootId)
        assertTrue(scan.completed)

        val allAssets = db.localMediaDao().getAssetsForRoot(root.rootId)
        val origAssetAfter = allAssets.first { it.assetId == origAssetId }
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS, origAssetAfter.availabilityStatus)
        assertEquals("Original/Film.mkv", origAssetAfter.relativePath)

        val copyAssets = allAssets.filter { it.relativePath == "CopyA/Film.mkv" || it.relativePath == "CopyB/Film.mkv" }
        assertEquals(2, copyAssets.size)
        assertTrue(copyAssets.all { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS })

        val dupSameDirAssets = allAssets.filter { it.fileName == "Dup.mkv" }
        assertEquals(2, dupSameDirAssets.size)
        assertTrue(dupSameDirAssets.all { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS })

        // Original edition must be AMBIGUOUS (no silent wrong-file substitution) while keeping progress intact!
        val origDetailsAfter = repo.getEditionWithDetails(UserProfileEntity.DEFAULT_ID, origEditionId)
        assertNotNull(origDetailsAfter)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS, origDetailsAfter!!.edition.availabilityStatus)
        assertEquals(LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS, origDetailsAfter.edition.matchConfidence)
        assertEquals(500_000L, origDetailsAfter.progress?.confirmedPartPositionMs)
        assertNull("Ambiguous edition must not silently open a guessed file", repo.buildOpenRequest(UserProfileEntity.DEFAULT_ID, origEditionId))
    }

    @Test
    fun scenario07_canceledMidScan_publishesPartialProgress_andDoesNotMarkUnscannedAssetsMissing() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-cancel")
        val dirRef = "file:///media/large"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-CANCEL",
            displayName = "LargeLibrary",
            entries = listOf(
                FakeFileSpec(providerFileId = "p1", relativePath = "Batch1/V1.mkv", fileName = "V1.mkv", content = "vid-1"),
                FakeFileSpec(providerFileId = "p2", relativePath = "Batch2/V2.mkv", fileName = "V2.mkv", content = "vid-2"),
                FakeFileSpec(providerFileId = "p3", relativePath = "Batch3/V3.mkv", fileName = "V3.mkv", content = "vid-3"),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "LargeLibrary")
        assertTrue(repo.scanner.scanRoot(root.rootId, batchSize = 2).completed)

        val v3Before = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).first { it.edition.title == "V3" }
        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = v3Before.edition.editionId,
            partAssetId = v3Before.parts.single().assetId,
            confirmedPartPositionMs = 777_000L,
        )

        // Add a brand-new video in batch 1 and split into 3 batches (batchSize = 2: [V0_New, V1], [V2], [V3]).
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-CANCEL",
            displayName = "LargeLibrary",
            entries = listOf(
                FakeFileSpec(providerFileId = "p0", relativePath = "Batch1/V0_New.mkv", fileName = "V0_New.mkv", content = "vid-0-new"),
                FakeFileSpec(providerFileId = "p1", relativePath = "Batch1/V1.mkv", fileName = "V1.mkv", content = "vid-1"),
                FakeFileSpec(providerFileId = "p2", relativePath = "Batch2/V2.mkv", fileName = "V2.mkv", content = "vid-2"),
                FakeFileSpec(providerFileId = "p3", relativePath = "Batch3/V3.mkv", fileName = "V3.mkv", content = "vid-3"),
            ),
        )

        val batch1Persisted = CompletableDeferred<Unit>()
        val blockBeforeBatch2 = CompletableDeferred<Unit>()
        fs.onBeforeBatch = { batchIdx ->
            if (batchIdx == 1) {
                batch1Persisted.complete(Unit)
                blockBeforeBatch2.await()
            }
        }

        val progressEvents = CopyOnWriteArrayList<LocalMediaScanProgress>()
        val scanJob = launch(Dispatchers.Default) {
            try {
                repo.scanner.scanRoot(rootId = root.rootId, batchSize = 2) { progressEvents.add(it) }
            } catch (_: CancellationException) {
                // Expected cancellation after batch 1.
            }
        }

        withTimeout(5_000L) { batch1Persisted.await() }
        scanJob.cancelAndJoin()

        val terminal = progressEvents.lastOrNull()
        assertNotNull(terminal)
        assertTrue("Expected canceled flag on final progress event", terminal!!.isCanceled)
        assertFalse(terminal.completed)
        assertFalse(terminal.isRunning)
        assertEquals(2, terminal.videoCount)

        // Batch 1's new video must be published to Room.
        val assetsAfterCancel = db.localMediaDao().getAssetsForRoot(root.rootId)
        val v0Asset = assetsAfterCancel.firstOrNull { it.fileName == "V0_New.mkv" }
        assertNotNull("Expected batch 1 partial asset to be persisted", v0Asset)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, v0Asset!!.availabilityStatus)

        // Unscanned existing videos from batches 2 & 3 MUST remain AVAILABLE (never falsely marked MISSING!).
        val v2Asset = assetsAfterCancel.first { it.fileName == "V2.mkv" }
        val v3Asset = assetsAfterCancel.first { it.fileName == "V3.mkv" }
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, v2Asset.availabilityStatus)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, v3Asset.availabilityStatus)

        val v3After = repo.getEditionWithDetails(UserProfileEntity.DEFAULT_ID, v3Before.edition.editionId)
        assertNotNull(v3After)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, v3After!!.edition.availabilityStatus)
        assertEquals(777_000L, v3After.progress?.confirmedPartPositionMs)
    }

    @Test
    fun scenario08_inaccessibleChildDirectory_recordedInSkippedEntries_readableVideosStillIndexed() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-skip")
        val dirRef = "file:///media/mixed"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-SKIP",
            displayName = "MixedAccess",
            entries = listOf(
                FakeFileSpec(
                    relativePath = "RestrictedDir",
                    fileName = "RestrictedDir",
                    isDirectory = true,
                    accessible = false,
                    inaccessibleReason = "Permission denied",
                ),
                FakeFileSpec(
                    providerFileId = "good-1",
                    relativePath = "Readable/Feature.mkv",
                    fileName = "Feature.mkv",
                    content = "readable-video-bytes",
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "MixedAccess")
        val progress = repo.scanRoot(root.rootId)

        assertTrue(progress.completed)
        assertEquals(1, progress.skippedCount)
        assertEquals(listOf(LocalSkippedEntry("RestrictedDir", "Permission denied")), progress.skippedEntries)
        assertEquals(1, progress.videoCount)
        assertEquals(1, repo.getRoot(root.rootId)?.lastSkippedCount)

        val editions = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        assertEquals(1, editions.size)
        assertEquals("Feature", editions.single().edition.title)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, editions.single().edition.availabilityStatus)
    }

    @Test
    fun scenario09_subtitleMatching_neverCrossMatchesAcrossEpisodesOrSiblingFolders() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-subs")
        val dirRef = "file:///media/tv"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-TV",
            displayName = "TV",
            entries = listOf(
                FakeFileSpec(providerFileId = "ep1", relativePath = "Season1/Show S01E01.mkv", fileName = "Show S01E01.mkv", content = "ep1-bytes"),
                FakeFileSpec(providerFileId = "ep2", relativePath = "Season1/Show S01E02.mkv", fileName = "Show S01E02.mkv", content = "ep2-bytes"),
                FakeFileSpec(providerFileId = "sub-ep2", relativePath = "Season1/Show S01E02.en.srt", fileName = "Show S01E02.en.srt", content = "sub-ep2"),
                FakeFileSpec(providerFileId = "sub-loose", relativePath = "Season1/Show.en.srt", fileName = "Show.en.srt", content = "sub-loose"),
                // Unrelated sibling directory with matching episode name must never match Season1/Show S01E01.mkv.
                FakeFileSpec(providerFileId = "sub-other-dir", relativePath = "OtherFolder/Show S01E01.fr.srt", fileName = "Show S01E01.fr.srt", content = "sub-other"),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "TV")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val editions = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        val ep1 = editions.first { it.parts.single().fileName == "Show S01E01.mkv" }
        val ep2 = editions.first { it.parts.single().fileName == "Show S01E02.mkv" }

        assertTrue("Show S01E01.mkv must NOT match S01E02.en.srt, Show.en.srt, or sibling-folder srt", ep1.tracks.isEmpty())
        assertEquals(1, ep2.tracks.size)
        assertEquals("en", ep2.tracks.single().language)
        assertFalse(ep2.tracks.single().isAmbiguous)

        // Also verify ambiguous multi-cut shared stem subtitle marks isAmbiguous = true instead of guessing silently.
        val cutVideos = listOf(
            LocalMediaAssetEntity(assetId = "v-t", rootId = "r", relativePath = "Film/Movie Theatrical.mkv", fileName = "Movie Theatrical.mkv"),
            LocalMediaAssetEntity(assetId = "v-e", rootId = "r", relativePath = "Film/Movie Extended.mkv", fileName = "Movie Extended.mkv"),
        )
        val sharedSub = listOf(
            LocalMediaAssetEntity(
                assetId = "s-1",
                rootId = "r",
                relativePath = "Film/Movie.pt-BR.commentary.srt",
                fileName = "Movie.pt-BR.commentary.srt",
                mediaKind = LocalMediaAssetEntity.KIND_SUBTITLE,
            ),
        )
        val ambigMatches = LocalSubtitleMatcher.matchSingleDirectory(cutVideos, sharedSub)
        assertEquals(2, ambigMatches.size)
        assertTrue(ambigMatches.all { it.isAmbiguous })
        assertTrue(ambigMatches.all { it.metadata.language == "pt-BR" && it.metadata.role == "commentary" })
    }

    @Test
    fun scenario10_multipartStacking_stacksSequentialParts_keepsDistinctCutsSeparate() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-multipart")
        val dirRef = "file:///media/cuts"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-CUTS",
            displayName = "Cuts",
            entries = listOf(
                FakeFileSpec(providerFileId = "cd1", relativePath = "Epic/Movie CD1.mkv", fileName = "Movie CD1.mkv", content = "epic-cd1-bytes"),
                FakeFileSpec(providerFileId = "cd2", relativePath = "Epic/Movie CD2.mkv", fileName = "Movie CD2.mkv", content = "epic-cd2-bytes"),
                FakeFileSpec(providerFileId = "th", relativePath = "Cuts/Saga Theatrical.mkv", fileName = "Saga Theatrical.mkv", content = "saga-theatrical-bytes"),
                FakeFileSpec(providerFileId = "ex", relativePath = "Cuts/Saga Extended.mkv", fileName = "Saga Extended.mkv", content = "saga-extended-bytes"),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "Cuts")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val editions = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        assertEquals(3, editions.size)

        val stacked = editions.first { it.edition.title == "Movie" }
        assertEquals(LocalMediaEditionEntity.CONFIDENCE_MULTIPART, stacked.edition.matchConfidence)
        assertEquals(2, stacked.parts.size)
        assertEquals(listOf("Movie CD1.mkv", "Movie CD2.mkv"), stacked.parts.map { it.fileName })

        // Verify LocalMultipartTimeline wrapper over Dialbird's MultipartTimeline arithmetic.
        val timeline = LocalMultipartResolver.createTimeline(
            partAssetIds = stacked.parts.map { it.assetId },
            partDurationsMs = longArrayOf(3_600_000L, 3_000_000L),
        )
        assertEquals(6_600_000L, timeline.totalDurationMs())
        assertEquals(4_200_000L, timeline.knownTitlePositionMsOrNull(stacked.parts[1].assetId, 600_000L))
        assertEquals(stacked.parts[1].assetId to 600_000L, timeline.resolvePartAndOffset(4_200_000L))
        assertEquals(stacked.parts[1].assetId to 30_000L, timeline.resolveRelativeJump(stacked.parts[0].assetId, 3_590_000L, 40_000L))

        // Verify Theatrical and Extended remain 2 separate editions sharing workGroupKey.
        val sagaEditions = editions.filter { it.edition.title == "Saga" }.sortedBy { it.edition.cutLabel }
        assertEquals(2, sagaEditions.size)
        assertEquals(listOf("Extended", "Theatrical"), sagaEditions.map { it.edition.cutLabel })
        assertNotEquals(sagaEditions[0].edition.editionId, sagaEditions[1].edition.editionId)
        assertEquals(sagaEditions[0].edition.workGroupKey, sagaEditions[1].edition.workGroupKey)
    }

    @Test
    fun scenario11_forgetRoot_removesCatalogOnly_zeroFsDeletes_zeroRemoteOutboxWrites() = runBlocking {
        val fs = FakeLocalMediaPlatformFs(deviceId = "dev-forget")
        val dirRef = "file:///media/forget"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-FORGET",
            displayName = "Forgettable",
            entries = listOf(
                FakeFileSpec(providerFileId = "f1", relativePath = "Alpha.mkv", fileName = "Alpha.mkv", content = "alpha-video-bytes"),
                FakeFileSpec(providerFileId = "f2", relativePath = "Alpha.en.srt", fileName = "Alpha.en.srt", content = "alpha-sub-bytes"),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "Forgettable")
        assertTrue(repo.scanRoot(root.rootId).completed)

        val ed = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = ed.edition.editionId,
            partAssetId = ed.parts.single().assetId,
            confirmedPartPositionMs = 123_000L,
            durationMs = 1_200_000L,
        )

        val fsProbeCountBeforeForget = fs.probeCalls.get()
        val fsEnumerateCountBeforeForget = fs.enumerateCalls.get()

        repo.forgetRoot(root.rootId)

        // Catalog entries are completely removed from Room.
        assertNull(repo.getRoot(root.rootId))
        assertTrue(db.localMediaDao().getAssetsForRoot(root.rootId).isEmpty())
        assertTrue(db.localMediaDao().getEditionsForRoot(root.rootId).isEmpty())
        assertTrue(db.localMediaDao().getTracksForEdition(ed.edition.editionId).isEmpty())

        // Zero filesystem touch or mutation during forgetRoot, and underlying files remain intact.
        assertEquals(fsProbeCountBeforeForget, fs.probeCalls.get())
        assertEquals(fsEnumerateCountBeforeForget, fs.enumerateCalls.get())
        assertEquals(2, fs.mountedEntries(dirRef).size)

        // Zero rows written to Plex/Jellyfin offline progress outbox or remote playback_progress.
        assertEquals(0L, countPlexOutboxRows())
        assertEquals(0L, countRemotePlaybackProgressRows())
    }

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
    )

    private data class MountedVolume(
        val volumeId: String,
        val displayName: String,
        val permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        val entries: List<FakeFileSpec> = emptyList(),
        val singleFile: FakeFileSpec? = null,
    )

    private class FakeLocalMediaPlatformFs(
        override val deviceId: String,
    ) : LocalMediaPlatformFs {
        private val mounts = LinkedHashMap<String, MountedVolume>()
        val probeCalls = AtomicInteger(0)
        val enumerateCalls = AtomicInteger(0)
        var onBeforeBatch: (suspend (Int) -> Unit)? = null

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

        fun unmount(accessRef: String) {
            mounts.remove(accessRef)
        }

        fun mountedEntries(accessRef: String): List<FakeFileSpec> = mounts[accessRef]?.entries.orEmpty()

        override suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult {
            probeCalls.incrementAndGet()
            val m = mounts[platformAccessRef]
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
            val m = mounts[platformAccessRef] ?: return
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

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? {
            val m = mounts[platformAccessRef] ?: return null
            return m.singleFile?.toFsEntry()
        }

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String {
            val m = mounts[platformAccessRef] ?: return ""
            val spec = m.singleFile?.takeIf {
                (providerFileId.isNotBlank() && it.providerFileId == providerFileId) ||
                    LocalMediaPathUtils.normalizeRelativePath(it.relativePath) == LocalMediaPathUtils.normalizeRelativePath(relativePath)
            } ?: m.entries.firstOrNull {
                (providerFileId.isNotBlank() && it.providerFileId == providerFileId) ||
                    LocalMediaPathUtils.normalizeRelativePath(it.relativePath) == LocalMediaPathUtils.normalizeRelativePath(relativePath)
            } ?: return ""
            val bytes = spec.content.encodeToByteArray()
            return LocalMediaFingerprinter.buildFingerprint(
                sizeBytes = bytes.size.toLong(),
                headBytes = bytes,
                tailBytes = bytes,
            )
        }

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? {
            val m = mounts[rootAccessRef] ?: return null
            if (m.permissionStatus != LocalPermissionStatus.GRANTED) return null
            return if (m.singleFile != null) {
                rootAccessRef
            } else {
                "$rootAccessRef/${asset.relativePath}"
            }
        }

        private fun FakeFileSpec.toFsEntry(): LocalMediaFsEntry {
            val bytes = content.encodeToByteArray()
            return LocalMediaFsEntry(
                providerFileId = providerFileId,
                relativePath = relativePath,
                fileName = fileName,
                isDirectory = isDirectory,
                sizeBytes = if (isDirectory) 0L else bytes.size.toLong(),
                modifiedEpochMs = modifiedEpochMs,
                mimeType = mimeType,
                accessible = accessible,
                inaccessibleReason = inaccessibleReason,
            )
        }
    }
}
