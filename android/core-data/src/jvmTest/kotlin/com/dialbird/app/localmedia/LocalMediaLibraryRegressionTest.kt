package com.dialbird.app.localmedia

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.player.TuneTimingBreakdown
import com.dialbird.app.player.TuneTimingStage
import com.dialbird.app.player.TuneTimingTracker
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Round 2 permanent regression tests closing G02-data (external ID extraction & clean title stripping)
 * and G01-data (strict same-path different-volume swap rejection with progress preservation & reconnect).
 */
class LocalMediaLibraryRegressionTest {
    private val db: DialbirdDatabase = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val clockMs = AtomicLong(1_767_100_000_000L)
    private fun nextClock(): Long = clockMs.incrementAndGet()

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun encodeAndDecodeExternalIdsJson_normalizesAndHandlesMalformedInputs() {
        assertEquals("", encodeExternalIdsJson(emptyMap()))
        assertEquals("", encodeExternalIdsJson(mapOf(" " to "123", "imdb" to "  ")))
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson(""))
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson("{}"))
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson("not valid json"))
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson("""{"imdb":null,"tmdb":""}"""))
        // Strict JSON + reject non-string primitives (boolean/number).
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson("""{imdb:tt1160419}"""))
        assertEquals(emptyMap<String, String>(), decodeExternalIdsJson("""{"tmdb":true,"tvdb":393189}"""))
        // Deterministic tie-breaking for colliding mixed-case keys.
        assertEquals(
            encodeExternalIdsJson(linkedMapOf("IMDB" to "TT1160419", "imdb" to "tt0000001")),
            encodeExternalIdsJson(linkedMapOf("imdb" to "tt0000001", "IMDB" to "TT1160419")),
        )

        val encoded = encodeExternalIdsJson(
            mapOf(
                "TMDB" to " 438631 ",
                "IMDB" to " TT1160419 ",
                "tvdb" to "393189",
            ),
        )
        assertEquals("""{"imdb":"tt1160419","tmdb":"438631","tvdb":"393189"}""", encoded)
        assertEquals(
            mapOf("imdb" to "tt1160419", "tmdb" to "438631", "tvdb" to "393189"),
            decodeExternalIdsJson(encoded),
        )
    }

    @Test
    fun g02_externalIdParsing_allTagFormats_cleanTitleStripping_andPersistence() = runBlocking {
        val fs = FakePlatformFs(deviceId = "dev-g02-ext-ids")
        val dirRef = "E:/Movies"
        fs.mountDirectory(
            accessRef = dirRef,
            volumeId = "VOL-EXT-01",
            displayName = "Movies",
            entries = listOf(
                FakeFile(
                    providerFileId = "f-dune",
                    relativePath = "Dune (2021) {imdb-tt1160419}.mkv",
                    fileName = "Dune (2021) {imdb-tt1160419}.mkv",
                    content = "dune-video-bytes-001",
                ),
                FakeFile(
                    providerFileId = "f-matrix-bracket",
                    relativePath = "SciFi/The Matrix (1999) [imdb-tt0133093] [tmdb-603].mkv",
                    fileName = "The Matrix (1999) [imdb-tt0133093] [tmdb-603].mkv",
                    content = "matrix-video-bytes-002",
                ),
                FakeFile(
                    providerFileId = "f-arrival-imdbid",
                    relativePath = "SciFi/Arrival (2016) [imdbid-tt2543164] [tmdbid-329865].mkv",
                    fileName = "Arrival (2016) [imdbid-tt2543164] [tmdbid-329865].mkv",
                    content = "arrival-video-bytes-003",
                ),
                FakeFile(
                    providerFileId = "f-blade-paren",
                    relativePath = "Classics/Blade Runner (1982) (imdb-tt0083658) {tmdb-78} Final Cut.mkv",
                    fileName = "Blade Runner (1982) (imdb-tt0083658) {tmdb-78} Final Cut.mkv",
                    content = "blade-runner-video-bytes-004",
                ),
                FakeFile(
                    providerFileId = "f-tv-tags",
                    relativePath = "TV/Andor S01E01 {tvdb-393189}.mkv",
                    fileName = "Andor S01E01 {tvdb-393189}.mkv",
                    content = "andor-video-bytes-005",
                ),
                FakeFile(
                    providerFileId = "f-tv-bracket",
                    relativePath = "TV/Severance S01E01 [tvdb-371980].mkv",
                    fileName = "Severance S01E01 [tvdb-371980].mkv",
                    content = "severance-video-bytes-006",
                ),
                FakeFile(
                    providerFileId = "f-tv-tvdbid",
                    relativePath = "TV/Foundation S01E01 [tvdbid-366924].mkv",
                    fileName = "Foundation S01E01 [tvdbid-366924].mkv",
                    content = "foundation-video-bytes-007",
                ),
                // Immediate parent directory tag + filename override on imdb while keeping parent tmdb.
                FakeFile(
                    providerFileId = "f-parent-merge",
                    relativePath = "Archive/Interstellar (2014) [tmdb-157336] [imdb-tt0000001]/Interstellar (2014) {imdb-tt0816692}.mkv",
                    fileName = "Interstellar (2014) {imdb-tt0816692}.mkv",
                    content = "interstellar-video-bytes-008",
                ),
                // Immediate parent folder ONLY (filename has no tags).
                FakeFile(
                    providerFileId = "f-parent-only",
                    relativePath = "Library/Heat (1995) {imdb-tt0113277} {tmdb-949}/Heat (1995).mkv",
                    fileName = "Heat (1995).mkv",
                    content = "heat-video-bytes-009",
                ),
                // Grandparent tag MUST NOT bleed into child folder without tags.
                FakeFile(
                    providerFileId = "f-grandparent-no-bleed",
                    relativePath = "Collection {imdb-tt9999999}/PlainMovie/PlainMovie (2020).mkv",
                    fileName = "PlainMovie (2020).mkv",
                    content = "plain-video-bytes-010",
                ),
                // Multipart stack carrying external ID tag.
                FakeFile(
                    providerFileId = "f-mp-1",
                    relativePath = "Epic/Lord of the Rings (2001) {imdb-tt0120737} CD1.mkv",
                    fileName = "Lord of the Rings (2001) {imdb-tt0120737} CD1.mkv",
                    content = "lotr-cd1-bytes-011",
                ),
                FakeFile(
                    providerFileId = "f-mp-2",
                    relativePath = "Epic/Lord of the Rings (2001) {imdb-tt0120737} CD2.mkv",
                    fileName = "Lord of the Rings (2001) {imdb-tt0120737} CD2.mkv",
                    content = "lotr-cd2-bytes-012",
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(dirRef, "Movies")
        val progress = repo.scanRoot(root.rootId)
        assertTrue(progress.completed)
        assertFalse(progress.volumeMismatch)

        val editions = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        assertEquals(11, editions.size)

        val dune = editions.single { it.parts.singleOrNull()?.providerFileId == "f-dune" }
        assertEquals("Dune", dune.edition.title)
        assertEquals(2021, dune.edition.year)
        assertEquals("dune:2021", dune.edition.workGroupKey)
        assertEquals("""{"imdb":"tt1160419"}""", dune.edition.externalIdsJson)
        assertEquals(mapOf("imdb" to "tt1160419"), dune.externalIds)
        // Verify getEditionWithDetails also hydrates externalIds from Room.
        val duneFetched = repo.getEditionWithDetails(UserProfileEntity.DEFAULT_ID, dune.edition.editionId)
        assertNotNull(duneFetched)
        assertEquals(mapOf("imdb" to "tt1160419"), duneFetched!!.externalIds)

        val matrix = editions.single { it.parts.singleOrNull()?.providerFileId == "f-matrix-bracket" }
        assertEquals("The Matrix", matrix.edition.title)
        assertEquals(1999, matrix.edition.year)
        assertEquals(mapOf("imdb" to "tt0133093", "tmdb" to "603"), matrix.externalIds)

        val arrival = editions.single { it.parts.singleOrNull()?.providerFileId == "f-arrival-imdbid" }
        assertEquals("Arrival", arrival.edition.title)
        assertEquals(2016, arrival.edition.year)
        assertEquals(mapOf("imdb" to "tt2543164", "tmdb" to "329865"), arrival.externalIds)

        val blade = editions.single { it.parts.singleOrNull()?.providerFileId == "f-blade-paren" }
        assertEquals("Blade Runner", blade.edition.title)
        assertEquals(1982, blade.edition.year)
        assertEquals("Final Cut", blade.edition.cutLabel)
        assertEquals(mapOf("imdb" to "tt0083658", "tmdb" to "78"), blade.externalIds)

        val andor = editions.single { it.parts.singleOrNull()?.providerFileId == "f-tv-tags" }
        assertEquals("Andor S01E01", andor.edition.title)
        assertEquals(mapOf("tvdb" to "393189"), andor.externalIds)

        val severance = editions.single { it.parts.singleOrNull()?.providerFileId == "f-tv-bracket" }
        assertEquals("Severance S01E01", severance.edition.title)
        assertEquals(mapOf("tvdb" to "371980"), severance.externalIds)

        val foundation = editions.single { it.parts.singleOrNull()?.providerFileId == "f-tv-tvdbid" }
        assertEquals("Foundation S01E01", foundation.edition.title)
        assertEquals(mapOf("tvdb" to "366924"), foundation.externalIds)

        val interstellar = editions.single { it.parts.singleOrNull()?.providerFileId == "f-parent-merge" }
        assertEquals("Interstellar", interstellar.edition.title)
        assertEquals(2014, interstellar.edition.year)
        assertEquals(mapOf("imdb" to "tt0816692", "tmdb" to "157336"), interstellar.externalIds)

        val heat = editions.single { it.parts.singleOrNull()?.providerFileId == "f-parent-only" }
        assertEquals("Heat", heat.edition.title)
        assertEquals(1995, heat.edition.year)
        assertEquals(mapOf("imdb" to "tt0113277", "tmdb" to "949"), heat.externalIds)

        val plain = editions.single { it.parts.singleOrNull()?.providerFileId == "f-grandparent-no-bleed" }
        assertEquals("PlainMovie", plain.edition.title)
        assertEquals(2020, plain.edition.year)
        assertEquals("", plain.edition.externalIdsJson)
        assertTrue(plain.externalIds.isEmpty())

        val lotr = editions.single { it.parts.size == 2 }
        assertEquals(LocalMediaEditionEntity.CONFIDENCE_MULTIPART, lotr.edition.matchConfidence)
        assertEquals("Lord of the Rings", lotr.edition.title)
        assertEquals(2001, lotr.edition.year)
        assertEquals(mapOf("imdb" to "tt0120737"), lotr.externalIds)
    }

    @Test
    fun g02_openSingleFile_extractsExternalIdsFromFilenameAndParentDirectory_andRejectsMalformedTags() = runBlocking {
        val fs = FakePlatformFs(deviceId = "dev-g02-single")
        val ref = "file:///media/Dune (2021) [tmdb-438631]/Dune (2021) {imdb-tt1160419}.mkv"
        fs.mountSingleFile(
            accessRef = ref,
            volumeId = "VOL-SINGLE-1",
            entry = FakeFile(
                providerFileId = "sf-1",
                relativePath = "Dune (2021) {imdb-tt1160419}.mkv",
                fileName = "Dune (2021) {imdb-tt1160419}.mkv",
                content = "single-file-dune-bytes",
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val opened = repo.openSingleFile(platformAccessRef = ref)
        assertNotNull(opened)
        assertEquals("Dune", opened!!.edition.title)
        assertEquals(2021, opened.edition.year)
        assertEquals("""{"imdb":"tt1160419","tmdb":"438631"}""", opened.edition.externalIdsJson)
        assertEquals(mapOf("imdb" to "tt1160419", "tmdb" to "438631"), opened.externalIds)

        // Malformed or mismatched-bracket tags must NOT be parsed as valid IDs.
        assertTrue(LocalMediaExternalIdParser.parseTagsFromSegment("Film {imdb-123456}.mkv").isEmpty())
        assertTrue(LocalMediaExternalIdParser.parseTagsFromSegment("Film [tmdb-abc].mkv").isEmpty())
        assertTrue(LocalMediaExternalIdParser.parseTagsFromSegment("Film {imdb-tt1160419].mkv").isEmpty())
        assertTrue(LocalMediaExternalIdParser.parseTagsFromSegment("Film [tvdb-0].mkv").isEmpty())
    }

    @Test
    fun g01_samePathDifferentVolumeSwap_rejectedOnPlaybackAndRescan_thenOriginalDriveReconnectsCleanly() = runBlocking {
        val fs = FakePlatformFs(deviceId = "dev-g01-swap")
        val mountPath = "E:/RemovableMedia"
        val origBytes = "original-drive-a-dune-2021-master-bytes-abcdef"

        // 1. Mount original drive A (vol-A), scan, and save confirmed progress.
        fs.mountDirectory(
            accessRef = mountPath,
            volumeId = "vol-A",
            displayName = "Archive SSD",
            entries = listOf(
                FakeFile(
                    providerFileId = "",
                    relativePath = "Movies/Dune (2021) {imdb-tt1160419}.mkv",
                    fileName = "Dune (2021) {imdb-tt1160419}.mkv",
                    content = origBytes,
                ),
            ),
        )

        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(mountPath, "Archive SSD")
        val initialScan = repo.scanRoot(root.rootId)
        assertTrue(initialScan.completed)
        assertFalse(initialScan.volumeMismatch)

        val initialDetails = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        val originalEditionId = initialDetails.edition.editionId
        val originalAssetId = initialDetails.parts.single().assetId
        val originalFingerprint = initialDetails.parts.single().contentFingerprint
        assertEquals(mapOf("imdb" to "tt1160419"), initialDetails.externalIds)

        repo.saveConfirmedProgress(
            profileId = UserProfileEntity.DEFAULT_ID,
            editionId = originalEditionId,
            partAssetId = originalAssetId,
            confirmedPartPositionMs = 1_845_000L,
            knownTitlePositionMs = 1_845_000L,
            durationMs = 9_300_000L,
            completed = false,
        )

        // 2. Swap in unrelated drive B (vol-B) at the EXACT SAME mount path with decoy files!
        fs.mountDirectory(
            accessRef = mountPath,
            volumeId = "vol-B",
            displayName = "Unrelated USB",
            entries = listOf(
                FakeFile(
                    providerFileId = "",
                    relativePath = "Movies/Dune (2021) {imdb-tt1160419}.mkv",
                    fileName = "Dune (2021) {imdb-tt1160419}.mkv",
                    content = "unrelated-drive-b-spoofed-content-999999",
                ),
                FakeFile(
                    providerFileId = "",
                    relativePath = "Movies/Decoy (2025).mkv",
                    fileName = "Decoy (2025).mkv",
                    content = "decoy-drive-b-only-movie-bytes",
                ),
            ),
        )

        // 2a. resolvePlaybackRequest BEFORE any rescan MUST refuse playback and mark root/editions/assets DISCONNECTED.
        val playbackOnWrongDrive = repo.resolvePlaybackRequest(
            editionId = originalEditionId,
            profileId = UserProfileEntity.DEFAULT_ID,
        )
        assertNull("resolvePlaybackRequest MUST refuse playback when a different volume is mounted", playbackOnWrongDrive)
        assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, repo.getRoot(root.rootId)?.permissionStatus)
        val afterPlaybackReject = repo.getEditionWithDetails(UserProfileEntity.DEFAULT_ID, originalEditionId)!!
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, afterPlaybackReject.edition.availabilityStatus)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, afterPlaybackReject.parts.single().availabilityStatus)
        assertEquals(1_845_000L, afterPlaybackReject.progress?.confirmedPartPositionMs)

        // 2b. Rescanning root while drive B is mounted MUST reject volume swap without enumerating or indexing drive B!
        val enumCallsBeforeSwapScan = fs.enumerateCalls.get()
        val swapScan = repo.scanRoot(root.rootId)
        assertFalse("Rescan on different volume must not complete", swapScan.completed)
        assertTrue("Rescan on different volume must signal volumeMismatch", swapScan.volumeMismatch)
        assertNotNull(swapScan.errorMessage)
        assertTrue(swapScan.errorMessage!!.contains("Volume mismatch", ignoreCase = true))
        assertEquals("Scanner must not enumerate files from unrelated volume", enumCallsBeforeSwapScan, fs.enumerateCalls.get())

        // 2c. Reconnect at same path while drive B is mounted MUST also be rejected.
        assertNull(repo.reconnectRoot(root.rootId, mountPath))

        // Verify drive A's catalog, fingerprint, external IDs, and progress are completely untouched, and NO decoy indexed.
        val rootWhileSwapped = repo.getRoot(root.rootId)!!
        assertEquals("vol-A", rootWhileSwapped.volumeId)
        assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, rootWhileSwapped.permissionStatus)
        val editionsWhileSwapped = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        assertEquals("Must not index decoy editions from drive B", 1, editionsWhileSwapped.size)
        val preserved = editionsWhileSwapped.single()
        assertEquals(originalEditionId, preserved.edition.editionId)
        assertEquals(originalAssetId, preserved.parts.single().assetId)
        assertEquals(originalFingerprint, preserved.parts.single().contentFingerprint)
        assertEquals(mapOf("imdb" to "tt1160419"), preserved.externalIds)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED, preserved.edition.availabilityStatus)
        assertEquals(1_845_000L, preserved.progress?.confirmedPartPositionMs)

        // 3. Original drive A returns at the EXACT SAME mount path (also testing case-insensitive volumeId match VOL-A == vol-A).
        fs.mountDirectory(
            accessRef = mountPath,
            volumeId = "VOL-A",
            displayName = "Archive SSD",
            entries = listOf(
                FakeFile(
                    providerFileId = "",
                    relativePath = "Movies/Dune (2021) {imdb-tt1160419}.mkv",
                    fileName = "Dune (2021) {imdb-tt1160419}.mkv",
                    content = origBytes,
                ),
            ),
        )

        val reconnectScan = repo.scanRoot(root.rootId)
        assertTrue("Original drive returning must scan cleanly", reconnectScan.completed)
        assertFalse(reconnectScan.volumeMismatch)
        assertEquals(LocalMediaRootEntity.STATUS_GRANTED, repo.getRoot(root.rootId)?.permissionStatus)

        val restored = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()
        assertEquals(originalEditionId, restored.edition.editionId)
        assertEquals(originalAssetId, restored.parts.single().assetId)
        assertEquals(LocalMediaAssetEntity.AVAILABILITY_AVAILABLE, restored.edition.availabilityStatus)
        assertEquals(mapOf("imdb" to "tt1160419"), restored.externalIds)
        assertEquals(1_845_000L, restored.progress?.confirmedPartPositionMs)

        val resumedRequest = repo.resolvePlaybackRequest(
            editionId = originalEditionId,
            profileId = UserProfileEntity.DEFAULT_ID,
        )
        assertNotNull("Original drive returning must allow playback again", resumedRequest)
        assertEquals(originalAssetId, resumedRequest!!.resumePartAssetId)
        assertEquals(1_845_000L, resumedRequest.resumePartPositionMs)
        assertEquals(9_300_000L, resumedRequest.durationMs)
    }

    @Test
    fun g01_blankVolumeIdFailsClosed_reconnectRollsBackOnFailure_andProfileProgressIsolated() = runBlocking {
        val fs = FakePlatformFs(deviceId = "dev-g01-blank")
        val mountPath = "E:/Drive"
        val altPath = "F:/Other"
        fs.mountDirectory(
            accessRef = mountPath,
            volumeId = "vol-A",
            displayName = "SSD A",
            entries = listOf(
                FakeFile("p1", "Movies/Dune (2021).mkv", "Dune (2021).mkv", "dune-a-bytes"),
            ),
        )
        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot(mountPath, "SSD A")
        assertTrue(repo.scanRoot(root.rootId).completed)
        val ed = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).single()

        // Multi-profile progress isolation.
        repo.saveConfirmedProgress(UserProfileEntity.DEFAULT_ID, ed.edition.editionId, ed.parts.single().assetId, 120_000L, durationMs = 600_000L)
        assertNull(repo.listEditionsWithDetails("kids").single().progress)

        // B-H8: Blank probed volumeId against stored "vol-A" MUST fail closed on scan and playback.
        fs.mountDirectory(
            accessRef = mountPath,
            volumeId = "",
            displayName = "Unknown",
            entries = listOf(FakeFile("p2", "Movies/Decoy.mkv", "Decoy.mkv", "decoy-bytes")),
        )
        assertNull(repo.resolvePlaybackRequest(ed.edition.editionId, UserProfileEntity.DEFAULT_ID))
        val blankScan = repo.scanRoot(root.rootId)
        assertFalse(blankScan.completed)
        assertTrue(blankScan.volumeMismatch)
        assertEquals(1, repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID).size)

        // B-H8: Blank stored volumeId must NOT silently adopt probed "vol-B" during background scan.
        fs.mountDirectory(accessRef = "G:/Unbound", volumeId = "", displayName = "Unbound", entries = emptyList())
        val unboundRoot = repo.addLibraryRoot("G:/Unbound", "Unbound")
        fs.mountDirectory(
            accessRef = "G:/Unbound",
            volumeId = "vol-B",
            displayName = "Unbound",
            entries = listOf(FakeFile("p3", "Film.mkv", "Film.mkv", "film-bytes")),
        )
        assertTrue(repo.scanRoot(unboundRoot.rootId).completed)
        assertEquals("", repo.getRoot(unboundRoot.rootId)?.volumeId)

        // B-M13: reconnectRoot must roll back platformAccessRef when scanRoot fails.
        fs.mountDirectory(accessRef = altPath, volumeId = "vol-A", displayName = "SSD A", entries = emptyList())
        fs.failEnumerate = true
        assertNull(repo.reconnectRoot(root.rootId, altPath))
        val afterFailedReconnect = repo.getRoot(root.rootId)!!
        assertEquals(mountPath, afterFailedReconnect.platformAccessRef)
        assertEquals(LocalMediaRootEntity.STATUS_DISCONNECTED, afterFailedReconnect.permissionStatus)
    }

    @Test
    fun g02_externalIds_unicodeNfc_dotStrip_safPercent_andConflictingMultipart() = runBlocking {
        // Dot-separated stripping keeps Dr. Strangelove intact while collapsing ". ." artifact.
        assertEquals(
            "Dune.2021.1080p.mkv",
            LocalMediaExternalIdParser.stripExternalIdTokensFromFileName("Dune.2021.{imdb-tt1160419}.1080p.mkv"),
        )
        assertEquals(
            "Dr. Strangelove.1964.1080p.mkv",
            LocalMediaExternalIdParser.stripExternalIdTokensFromFileName("Dr. Strangelove.1964.{imdb-tt0057012}.1080p.mkv"),
        )

        // SAF percent-encoded content:// URI parent folder extraction.
        val safIds = LocalMediaExternalIdParser.extractExternalIds(
            fileName = "Dune.mkv",
            relativePath = "Dune.mkv",
            fallbackAccessRef = "content://com.android.externalstorage.documents/document/primary%3AMovies%2FDune%20%5Btmdb-438631%5D%2FDune.mkv",
        )
        assertEquals(mapOf("tmdb" to "438631"), safIds)

        // Conflicting multipart external IDs mark edition AMBIGUOUS with empty externalIds.
        val fs = FakePlatformFs(deviceId = "dev-g02-edges")
        fs.mountDirectory(
            accessRef = "E:/Edges",
            volumeId = "VOL-E",
            displayName = "Edges",
            entries = listOf(
                FakeFile("mp1", "Epic/Film (2001) {imdb-tt0120737} CD1.mkv", "Film (2001) {imdb-tt0120737} CD1.mkv", "cd1-bytes"),
                FakeFile("mp2", "Epic/Film (2001) {imdb-tt9999999} CD2.mkv", "Film (2001) {imdb-tt9999999} CD2.mkv", "cd2-bytes"),
                FakeFile("u1", "Drama/Cafe\u0301 (2020).mkv", "Cafe\u0301 (2020).mkv", "nfd-bytes"),
                FakeFile("u2", "drama/Caf\u00e9 (2020).mkv", "Caf\u00e9 (2020).mkv", "nfc-bytes"),
            ),
        )
        val repo = LocalMediaRepository(db = db, platformFs = fs, nowMs = ::nextClock)
        val root = repo.addLibraryRoot("E:/Edges", "Edges")
        assertTrue(repo.scanRoot(root.rootId).completed)
        val eds = repo.listEditionsWithDetails(UserProfileEntity.DEFAULT_ID)
        val epic = eds.single { it.parts.size == 2 }
        assertEquals(LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS, epic.edition.matchConfidence)
        assertTrue(epic.externalIds.isEmpty())

        // NFC NFD + case-insensitive parentDir collision must flag ambiguous assets instead of silently substituting.
        val cafeAssets = db.localMediaDao().getAssetsForRoot(root.rootId).filter { it.providerFileId in setOf("u1", "u2") }
        assertEquals(2, cafeAssets.size)
        // Unique providerFileIds remain distinct; verify without providerFileId collision check catches NFD/NFC + dir casing.
        val noProvFs = FakePlatformFs(deviceId = "dev-g02-nfc")
        noProvFs.mountDirectory(
            accessRef = "E:/Nfc",
            volumeId = "VOL-NFC",
            displayName = "Nfc",
            entries = listOf(
                FakeFile("", "Drama/Cafe\u0301 (2020).mkv", "Cafe\u0301 (2020).mkv", "bytes-1"),
                FakeFile("", "drama/Caf\u00e9 (2020).mkv", "Caf\u00e9 (2020).mkv", "bytes-2"),
            ),
        )
        val nfcRepo = LocalMediaRepository(db = db, platformFs = noProvFs, nowMs = ::nextClock)
        val nfcRoot = nfcRepo.addLibraryRoot("E:/Nfc", "Nfc")
        assertTrue(nfcRepo.scanRoot(nfcRoot.rootId).completed)
        val nfcAssets = db.localMediaDao().getAssetsForRoot(nfcRoot.rootId)
        assertTrue(nfcAssets.all { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS })
    }

    @Test
    fun wave0_localMediaFileUtilsAndTuneTimingTrackerContracts() {
        assertEquals("video/x-matroska", LocalMediaFileUtils.guessMimeType("Movie.MKV"))
        assertEquals("application/x-subrip", LocalMediaFileUtils.guessMimeType("sub.srt"))
        assertEquals("application/ttml+xml", LocalMediaFileUtils.guessMimeType("sub.ttml"))
        assertEquals("a_b.mp4", LocalMediaFileUtils.sanitizeDisplayName("a/b.mp4"))
        assertEquals(".hidden.mp4", LocalMediaFileUtils.sanitizeDisplayName(".hidden.mp4"))
        assertEquals(".._Movie_Name", LocalMediaFileUtils.sanitizeDisplayName("..\\Movie/Name\u202E\u0000."))
        assertEquals("", LocalMediaFileUtils.sanitizeDisplayName("."))
        assertEquals("", LocalMediaFileUtils.sanitizeDisplayName(".."))
        assertTrue(LocalMediaFileUtils.isSafeRelativeMediaPath("Movies/Dune (2021).mkv"))
        assertFalse(LocalMediaFileUtils.isSafeRelativeMediaPath("../escape.mkv"))
        assertFalse(LocalMediaFileUtils.isSafeRelativeMediaPath("Movies/file.mkv:ads"))
        assertFalse(LocalMediaFileUtils.isSafeRelativeMediaPath("Movies\\Dune.mkv"))
        assertFalse(LocalMediaFileUtils.isSafeRelativeMediaPath("/Movies/Dune.mkv"))

        val src = "0123456789abcdef".encodeToByteArray()
        var cursor = 0
        val out = ByteArray(10)
        val n = LocalMediaFileUtils.readFixedPrefixFully(
            readFn = { buf, off, len ->
                val take = minOf(3, len, src.size - cursor)
                if (take <= 0) -1 else {
                    src.copyInto(buf, off, cursor, cursor + take)
                    cursor += take
                    take
                }
            },
            buffer = out,
        )
        assertEquals(10, n)
        assertEquals("0123456789", out.decodeToString())

        val fp = LocalMediaFileUtils.computeBoundedHeadTailFingerprint(
            sizeBytes = src.size.toLong(),
            windowBytes = 4,
            readAt = { off, dst ->
                val start = off.toInt()
                val take = minOf(dst.size, src.size - start)
                src.copyInto(dst, 0, start, start + take)
                take
            },
        )
        assertEquals(
            LocalMediaFingerprinter.buildFingerprint(src.size.toLong(), src.copyOfRange(0, 4), src.copyOfRange(12, 16)),
            fp,
        )

        // TuneTimingBreakdown never hides negative skew as 0ms.
        val skewed = TuneTimingBreakdown(requestStartMs = 1_000L, responseHeadersMs = 900L, firstPacketMs = 1_000L)
        assertNull(skewed.headersLatencyMs)
        assertEquals(0L, skewed.firstPacketLatencyMs)

        // TuneTimingTracker gates by (slotId, openToken), never backfills, and requires confirmed video dims.
        var clock = 100L
        val tracker = TuneTimingTracker(clockNowMs = { clock })
        tracker.start(slotId = 0, openToken = 1L)
        clock = 150L
        assertFalse(tracker.mark(0, openToken = 1L, TuneTimingStage.FIRST_DECODED_FRAME, hasConfirmedVideoDims = false))
        assertTrue(tracker.mark(0, openToken = 1L, TuneTimingStage.FIRST_PACKET))
        assertNull(tracker.snapshot(0)?.responseHeadersMs)
        assertEquals(50L, tracker.snapshot(0)?.firstPacketLatencyMs)
        // Stale token mark and clear are ignored.
        tracker.start(slotId = 0, openToken = 2L)
        clock = 200L
        assertFalse(tracker.mark(0, openToken = 1L, TuneTimingStage.RESPONSE_HEADERS))
        tracker.clear(slotId = 0, openToken = 1L)
        assertEquals(150L, tracker.snapshot(0)?.requestStartMs)
        assertTrue(tracker.mark(0, openToken = 2L, TuneTimingStage.FIRST_DECODED_FRAME, hasConfirmedVideoDims = true))
        assertEquals(50L, tracker.snapshot(0)?.firstDecodedLatencyMs)
        tracker.clear(slotId = 0, openToken = 2L)
        assertNull(tracker.snapshot(0))
    }

    private data class FakeFile(
        val providerFileId: String = "",
        val relativePath: String,
        val fileName: String,
        val content: String = "",
        val modifiedEpochMs: Long = 100_000L,
    )

    private data class MountedVol(
        val volumeId: String,
        val displayName: String,
        val permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        val entries: List<FakeFile> = emptyList(),
        val singleFile: FakeFile? = null,
    )

    private class FakePlatformFs(
        override val deviceId: String,
    ) : LocalMediaPlatformFs {
        private val mounts = LinkedHashMap<String, MountedVol>()
        val enumerateCalls = AtomicInteger(0)
        var failEnumerate: Boolean = false

        fun mountDirectory(
            accessRef: String,
            volumeId: String,
            displayName: String,
            entries: List<FakeFile>,
            permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        ) {
            mounts[accessRef] = MountedVol(
                volumeId = volumeId,
                displayName = displayName,
                permissionStatus = permissionStatus,
                entries = entries,
            )
        }

        fun mountSingleFile(
            accessRef: String,
            volumeId: String,
            entry: FakeFile,
            permissionStatus: LocalPermissionStatus = LocalPermissionStatus.GRANTED,
        ) {
            mounts[accessRef] = MountedVol(
                volumeId = volumeId,
                displayName = entry.fileName,
                permissionStatus = permissionStatus,
                singleFile = entry,
            )
        }

        override suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult {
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
            if (failEnumerate) throw IllegalStateException("Injected enumeration failure")
            val m = mounts[platformAccessRef] ?: return
            if (m.entries.isNotEmpty()) {
                onBatch(m.entries.map { it.toEntry() })
            }
        }

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? =
            mounts[platformAccessRef]?.singleFile?.toEntry()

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
            return if (m.singleFile != null) rootAccessRef else "$rootAccessRef/${asset.relativePath}"
        }

        private fun FakeFile.toEntry(): LocalMediaFsEntry = LocalMediaFsEntry(
            providerFileId = providerFileId,
            relativePath = relativePath,
            fileName = fileName,
            isDirectory = false,
            sizeBytes = content.encodeToByteArray().size.toLong(),
            modifiedEpochMs = modifiedEpochMs,
            mimeType = "video/x-matroska",
            accessible = true,
        )
    }
}
