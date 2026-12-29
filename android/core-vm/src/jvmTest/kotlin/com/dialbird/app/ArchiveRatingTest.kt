package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.withTimeout

/** Maximum rating on archive playback that starts without a guide programme, and the adult flag on downloads. */
class ArchiveRatingTest {
    private val source = PlaylistSourceEntity(
        id = "s1",
        name = "Source",
        sourceType = SourceType.XTREAM.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        enabled = true,
    )
    private val channel = ChannelEntity(
        channelId = "c1",
        sourceId = "s1",
        title = "Channel c1",
        bucket = "News",
        tvgIdLower = "c1",
        streamRef = "xtream:live:555",
        visibility = "visible",
        hasCatchup = true,
        catchupType = "xc",
        catchupDays = 7,
    )

    /** TV-MA from two hours ago, TV-PG from four hours ago, nothing in the guide before that. */
    private suspend fun seed(
        store: DialbirdStore,
        db: DialbirdDatabase,
        engine: StoreTestPlaybackEngine,
        secrets: InMemorySecretStore,
        platform: ControllableStorePlatformHost,
    ): Long {
        engine.autoEmitReadyOnOpen = true
        assertNull(store.submitParentPin("2468", create = true))
        store.changeParentRules(store.uiState.value.parent.copy(maxRating = "TV-PG"))
        assertTrue(awaitCondition { store.uiState.value.parent.maxRating == "TV-PG" })
        secrets.setSecrets(
            "s1",
            SourceSecrets(xtreamBaseUrl = "https://archive.example.com", xtreamUsername = "u", xtreamPassword = "p"),
        )
        val nowSec = platform.nowMs / 1000L
        db.playlistSourceDao().upsert(source)
        db.channelDao().insertBatch(listOf(channel))
        db.epgProgramDao().insertBatch(
            listOf(
                programme(nowSec - 7_200L, "Late Film", "TV-MA"),
                programme(nowSec - 14_400L, "Quiz", "TV-PG"),
            ),
        )
        store.catalogProjection.reloadCatalogFromDb(force = true)
        awaitCatalog(store)
        store.uiStateAccess.update { it.copy(activeSection = NavSection.TV_GUIDE) }
        return nowSec
    }

    private suspend fun awaitCatalog(store: DialbirdStore) = assertTrue(
        awaitCondition {
            val st = store.uiState.value
            st.sources.any { it.id == "s1" } && st.visibleChannels.any { it.channelId == "c1" } &&
                store.singlePlayback.lookupEnabledChannelById("c1") != null
        },
    )

    private suspend fun lock(store: DialbirdStore) {
        store.relockOnHostDeactivated()
        assertTrue(store.uiState.value.parent.restricted)
        awaitCatalog(store)
    }

    private fun programme(startSec: Long, title: String, rating: String) = EpgProgramEntity(
        sourceId = "s1", tvgIdLower = "c1", startEpochSec = startSec, endEpochSec = startSec + 3_600L, title = title, contentRating = rating,
    )

    private fun resumable(startSec: Long) = PlaybackProgressEntity(
        itemKey = PlaybackProgressEntity.buildKey("catchup", "c1:$startSec"),
        itemType = "catchup",
        itemId = "c1:$startSec",
        title = "Saved",
        channelId = "c1",
        positionMs = 600_000L,
        durationMs = 3_600_000L,
        updatedAtEpochMs = 1L,
    )

    private suspend fun assertRefused(store: DialbirdStore, engine: StoreTestPlaybackEngine) {
        assertTrue(awaitCondition { store.uiState.value.activeSection == NavSection.SETTINGS })
        assertTrue(engine.openCalls.isEmpty())
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
    }

    @Test
    fun manualArchiveOverTheLimitIsRefused() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        lock(store)
        // Starts in the allowed programme and runs into the refused one.
        store.playManualCatchup(channel, startEpochSec = nowSec - 12_000L, durationMinutes = 120)
        assertRefused(store, engine)
    }

    @Test
    fun manualArchiveWithinTheLimitOrWithoutARatingOpens() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        lock(store)
        store.playManualCatchup(channel, startEpochSec = nowSec - 14_400L, durationMinutes = 60)
        assertTrue(awaitCondition { engine.openCalls.size == 1 })
        store.playManualCatchup(channel, startEpochSec = nowSec - 40_000L, durationMinutes = 60)
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
    }

    @Test
    fun resumingARefusedCatchupProgrammeStaysRefused() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        lock(store)
        store.openContinueWatchingItem(resumable(nowSec - 7_200L))
        assertRefused(store, engine)
    }

    @Test
    fun resumingCatchupOpensWhileUnlockedOrWithoutAGuideRow() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.openContinueWatchingItem(resumable(nowSec - 7_200L))
        assertTrue(awaitCondition { engine.openCalls.size == 1 })
        store.closeSinglePlayer()
        lock(store)
        store.openContinueWatchingItem(resumable(nowSec - 40_000L))
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
    }

    @Test
    fun relockingStopsAnArchiveOverTheLimit() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.playManualCatchup(channel, startEpochSec = nowSec - 7_200L, durationMinutes = 60)
        assertTrue(awaitCondition { engine.openCalls.size == 1 && store.uiState.value.singlePlayer.isSinglePlayerOpen })
        assertFalse(store.canEnterPictureInPicture())
        store.relockOnHostDeactivated()
        assertTrue(awaitCondition { !store.uiState.value.singlePlayer.isSinglePlayerOpen })
    }

    @Test
    fun relockingStopsAGuideProgrammeOverTheLimit() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.openCatchupProgram(channel, programme(nowSec - 7_200L, "Late Film", "TV-MA"))
        assertTrue(awaitCondition { engine.openCalls.size == 1 && store.uiState.value.singlePlayer.isSinglePlayerOpen })
        store.relockOnHostDeactivated()
        assertTrue(awaitCondition { !store.uiState.value.singlePlayer.isSinglePlayerOpen })
    }

    @Test
    fun relockingKeepsAnArchiveWithinTheLimit() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.playManualCatchup(channel, startEpochSec = nowSec - 14_400L, durationMinutes = 60)
        assertTrue(awaitCondition { engine.openCalls.size == 1 && store.uiState.value.singlePlayer.isSinglePlayerOpen })
        val priorJobs = store.jobs.activeTrackedSnapshot().toSet()
        store.relockOnHostDeactivated()
        assertTrue(store.uiState.value.parent.restricted)
        store.jobs.get(com.dialbird.app.store.ParentalSessionCoordinator.JOB_PARENT_FILTER)?.join()
        awaitCatalog(store)
        withTimeout(5_000L) { (store.jobs.activeTrackedSnapshot() - priorJobs).forEach { it.join() } }
        assertTrue(store.uiState.value.parent.restricted)
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        assertTrue(store.canEnterPictureInPicture())
    }

    private fun savedKey(startSec: Long) = PlaybackProgressEntity.buildKey("catchup", "c1:$startSec")

    private suspend fun assertContinueWatching(store: DialbirdStore, vararg startSecs: Long) {
        val expected = startSecs.map(::savedKey).toSet()
        val shown = {
            val st = store.uiState.value
            listOf(
                st.continueWatching.map { it.itemKey }.toSet(),
                st.unifiedContinueWatching.map { it.key }.toSet(),
                st.progressByKey.keys.toSet(),
            )
        }
        awaitCondition { shown().all { it == expected } }
        assertEquals(List(3) { expected }, shown())
    }

    @Test
    fun playedCatchupLeavesContinueWatchingWhileLockedAndReturnsAtItsPosition() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.catalogProjection.observeDatabase()
        // Not in the guide, so only playback knows this rating.
        val filmStart = nowSec - 40_000L
        val quizStart = nowSec - 14_400L
        db.playbackProgressDao().upsert(resumable(quizStart).copy(contentRating = "TV-PG"))
        store.openCatchupProgram(channel, programme(filmStart, "Old Film", "TV-MA"))
        assertTrue(awaitCondition { engine.openCalls.size == 1 && !store.singlePlayback.slot0AwaitingOpen })
        engine.slotPositions[0] = 600_000L
        engine.slotDurations[0] = 3_600_000L
        store.closeSinglePlayer()
        assertTrue(awaitCondition { db.playbackProgressDao().getByKey(savedKey(filmStart))?.contentRating == "TV-MA" })
        assertContinueWatching(store, filmStart, quizStart)

        lock(store)
        assertContinueWatching(store, quizStart)

        assertNull(store.submitParentPin("2468", create = false))
        assertContinueWatching(store, filmStart, quizStart)
        assertEquals(600_000L, store.uiState.value.progressByKey[savedKey(filmStart)]?.positionMs)
    }

    @Test
    fun catchupSavedWithoutARatingTakesItFromTheGuideOrStaysVisible() = runIsolatedStoreTest { store, db, engine, _, secrets, platform ->
        val nowSec = seed(store, db, engine, secrets, platform)
        store.catalogProjection.observeDatabase()
        val filmStart = nowSec - 7_200L
        val quizStart = nowSec - 14_400L
        val unknownStart = nowSec - 40_000L
        val dao = db.playbackProgressDao()
        dao.upsertAll(listOf(resumable(filmStart), resumable(quizStart), resumable(unknownStart)))
        assertTrue(
            awaitCondition {
                dao.getByKey(savedKey(filmStart))?.contentRating == "TV-MA" && dao.getByKey(savedKey(quizStart))?.contentRating == "TV-PG"
            },
        )
        assertEquals(resumable(filmStart).copy(contentRating = "TV-MA"), dao.getByKey(savedKey(filmStart)))
        assertEquals("", dao.getByKey(savedKey(unknownStart))?.contentRating)

        lock(store)
        assertContinueWatching(store, quizStart, unknownStart)
        assertNull(store.submitParentPin("2468", create = false))
        assertContinueWatching(store, filmStart, quizStart, unknownStart)
    }

    private val adultMovie = VodCatalogItem(
        id = "movie-1",
        sourceId = "s1",
        kind = VodKind.MOVIE,
        title = "Movie",
        categoryId = "c",
        categoryName = "Movies",
        streamRef = "42",
        isAdult = true,
    )

    private fun download(metadata: String) = VodDownloadEntity(
        downloadId = "dl-1",
        profileId = "default",
        sourceId = "s1",
        itemKind = "iptv_movie",
        itemId = "movie-1",
        title = "Movie",
        subtitle = "Movies",
        streamRef = "42",
        localPath = "/tmp/movie-1.mp4",
        markersJson = metadata,
        status = VodDownloadEntity.STATUS_COMPLETED,
    )

    @Test
    fun downloadFlaggedAsAdultIsHiddenOnlyWhileLocked() {
        val adult = download(OfflineDownloadMetadataCodec.encode(isAdult = true))
        val ordinary = download(OfflineDownloadMetadataCodec.encode())
        val locked = MainUiState(parent = ParentRules(enabled = true, unlocked = false, blockAdult = true))
        assertFalse(OfflineDownloadPolicy.canAccess(adult, locked))
        assertTrue(OfflineDownloadPolicy.canAccess(ordinary, locked))
        assertTrue(OfflineDownloadPolicy.canAccess(adult, locked.copy(parent = locked.parent.copy(unlocked = true))))
        assertTrue(OfflineDownloadPolicy.canAccess(adult, locked.copy(parent = locked.parent.copy(blockAdult = false))))
    }

    @Test
    fun newDownloadStoresTheProvidersAdultFlag() {
        val dir = Files.createTempDirectory("dialbird-adult-flag-").toFile()
        try {
            runIsolatedStoreTest(vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath)) { store, db, _, _, secrets, _ ->
                secrets.setSecrets(
                    "s1",
                    SourceSecrets(xtreamBaseUrl = "https://vod.example.com", xtreamUsername = "u", xtreamPassword = "p"),
                )
                store.uiStateAccess.update {
                    it.copy(enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true), iptvVodEnabled = true, sources = listOf(source))
                }
                assertTrue(store.enqueueIptvVodDownload(adultMovie).isNotEmpty())
                assertTrue(awaitCondition { db.vodDownloadDao().getAll().isNotEmpty() })
                assertTrue(OfflineDownloadMetadataCodec.decode(db.vodDownloadDao().getAll().single().markersJson).isAdult)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun earlierDownloadGetsTheAdultFlagFromTheLoadedCatalogue() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        store.catalogProjection.observeDatabase()
        val profileId = store.uiState.value.activeProfile.id
        db.vodDownloadDao().upsert(download(OfflineDownloadMetadataCodec.encode(contentRating = "PG")).copy(profileId = profileId))
        store.uiStateAccess.update {
            it.copy(
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                iptvVod = it.iptvVod.copy(items = listOf(adultMovie)),
            )
        }
        assertTrue(
            awaitCondition {
                db.vodDownloadDao().getById("dl-1")?.let { OfflineDownloadMetadataCodec.decode(it.markersJson).isAdult } == true
            },
        )
        assertEquals("PG", OfflineDownloadMetadataCodec.decode(db.vodDownloadDao().getById("dl-1")!!.markersJson).contentRating)
    }
}
