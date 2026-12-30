package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.SyncRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Permanent Section 9 EPG Performance tests for [com.dialbird.app.store.EpgGuideCoordinator]:
 * - Single `epgRevision` bumps keep `cachedSummaryByChannelId` warm (zero transient blanking),
 *   update changed channels cleanly, and purge dropped channel IDs after the sweep completes.
 * - Parental rule changes and profile switches still clear the summary cache immediately.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EpgGuideCoordinatorWarmCacheTest {

    private val ch1 = ChannelEntity(
        channelId = "ch-1",
        sourceId = "s1",
        streamRef = "https://example.com/1.ts",
        tvgId = "tvg1",
        tvgIdLower = "tvg1",
        title = "Channel One",
        rawGroup = "News",
        bucket = "News",
    )

    private val ch2 = ChannelEntity(
        channelId = "ch-2",
        sourceId = "s1",
        streamRef = "https://example.com/2.ts",
        tvgId = "tvg2",
        tvgIdLower = "tvg2",
        title = "Channel Two",
        rawGroup = "Sports",
        bucket = "Sports",
    )

    private fun program(tvg: String, title: String, start: Long, end: Long) = EpgProgramEntity(
        sourceId = "s1",
        tvgIdLower = tvg,
        startEpochSec = start,
        endEpochSec = end,
        title = title,
    )

    private suspend fun driveUntil(
        what: String,
        scheduler: TestCoroutineScheduler,
        platform: ControllableStorePlatformHost,
        stepMs: Long = 250L,
        maxSteps: Int = 200,
        condition: () -> Boolean,
    ) {
        repeat(maxSteps) {
            if (condition()) return
            platform.nowMs += stepMs
            platform.elapsedMs += stepMs
            scheduler.advanceTimeBy(stepMs)
            scheduler.runCurrent()
            delay(10L)
        }
        if (!condition()) fail("Timed out waiting for $what")
    }

    private fun withWarmGuideHarness(
        block: suspend (
            store: DialbirdStore,
            db: DialbirdDatabase,
            scheduler: TestCoroutineScheduler,
            platform: ControllableStorePlatformHost,
            startSec: Long,
            source: PlaylistSourceEntity,
        ) -> Unit,
    ) = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val worker = StandardTestDispatcher(scheduler)
        Dispatchers.setMain(worker)
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val scope = CoroutineScope(SupervisorJob() + worker)
        val platform = ControllableStorePlatformHost()
        val startSec = platform.nowMs / 1000L
        var store: DialbirdStore? = null
        try {
            val source = PlaylistSourceEntity(
                id = "s1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(ch1, ch2))
            db.epgProgramDao().insertBatch(
                listOf(
                    program("tvg1", "Morning Show v1", startSec - 600L, startSec + 7200L),
                    program("tvg2", "Sports Live", startSec - 600L, startSec + 7200L),
                ),
            )
            val created = DialbirdStore(
                parentScope = scope,
                dbProvider = { db },
                playbackEngine = StoreTestPlaybackEngine(),
                storePlatform = platform,
                ioDispatcher = worker,
                mainImmediate = worker,
                autoStartStartupLoads = false,
            ).also { store = it }
            val channels = listOf(ch1, ch2)
            created.hostLifecycle.isHostForeground = true
            created.catalogProjection.enabledChannelsById = channels.associateBy { it.channelId }
            created.uiStateHolder.update {
                it.copy(
                    sources = listOf(source),
                    allEnabledChannels = channels,
                    visibleChannels = channels,
                    favoriteChannelIds = setOf(ch1.channelId),
                    selectedBucket = "News",
                )
            }
            block(created, db, scheduler, platform, startSec, source)
        } finally {
            store?.onCleared()
            closeDatabaseAfterVirtualWork(scope, scheduler, db)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun epgRevisionBumpPreservesWarmCacheUpdatesChangedChannelAndPurgesDroppedChannel() =
        withWarmGuideHarness { store, db, scheduler, platform, startSec, _ ->
            store.epgGuide.rebuildEpgAndSportsIndex()
            driveUntil("initial guide summaries", scheduler, platform) {
                store.uiState.value.epgByChannelId["ch-1"]?.firstOrNull()?.title == "Morning Show v1" &&
                    store.uiState.value.epgByChannelId["ch-2"]?.firstOrNull()?.title == "Sports Live"
            }

            val observedKeySets = CopyOnWriteArrayList<Set<String>>()
            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            collectorScope.launch {
                store.uiState.collect { st -> observedKeySets.add(st.epgByChannelId.keys) }
            }
            try {
                // Update ch-1 title in DB and bump epgRevision.
                db.epgProgramDao().deleteBySource("s1")
                db.epgProgramDao().insertBatch(
                    listOf(
                        program("tvg1", "Morning Show v2", startSec - 600L, startSec + 7200L),
                        program("tvg2", "Sports Live", startSec - 600L, startSec + 7200L),
                    ),
                )
                SyncRepository.invalidateGuideProjection()

                // Warm cache MUST still retain both channels immediately after epgRevision bump (zero blanking).
                val warmBeforeSweep = store.epgGuide.summaryCacheSnapshotForTest()
                assertTrue("ch-1" in warmBeforeSweep, "ch-1 must stay warm in summary cache across epgRevision bump")
                assertTrue("ch-2" in warmBeforeSweep, "ch-2 must stay warm in summary cache across epgRevision bump")

                driveUntil("updated ch-1 title after epgRevision bump", scheduler, platform) {
                    store.uiState.value.epgByChannelId["ch-1"]?.firstOrNull()?.title == "Morning Show v2"
                }

                assertEquals("Sports Live", store.uiState.value.epgByChannelId["ch-2"]?.firstOrNull()?.title)
                assertTrue(
                    observedKeySets.all { keys -> "ch-1" in keys && "ch-2" in keys },
                    "guide must never blank either channel during an epgRevision refresh, observed=$observedKeySets",
                )
            } finally {
                collectorScope.cancel()
            }

            // Drop ch-2 from lineup and bump epgRevision -> ch-2 must be purged after the sweep completes.
            store.catalogProjection.enabledChannelsById = mapOf(ch1.channelId to ch1)
            store.uiStateHolder.update {
                it.copy(
                    catalogRevision = it.catalogRevision + 1L,
                    allEnabledChannels = listOf(ch1),
                    visibleChannels = listOf(ch1),
                )
            }
            SyncRepository.invalidateGuideProjection()
            store.epgGuide.rebuildEpgAndSportsIndex()

            driveUntil("dropped ch-2 purge", scheduler, platform) {
                "ch-2" !in store.epgGuide.summaryCacheSnapshotForTest() &&
                    "ch-2" !in store.uiState.value.epgByChannelId
            }

            assertFalse("ch-2" in store.epgGuide.summaryCacheSnapshotForTest(), "dropped channel must be purged after sweep")
            assertEquals("Morning Show v2", store.uiState.value.epgByChannelId["ch-1"]?.firstOrNull()?.title)
        }

    @Test
    fun parentalRuleChangeAndProfileSwitchClearSummaryCacheImmediately() =
        withWarmGuideHarness { store, _, scheduler, platform, _, _ ->
            store.epgGuide.rebuildEpgAndSportsIndex()
            driveUntil("initial summary cache population", scheduler, platform) {
                "ch-1" in store.epgGuide.summaryCacheSnapshotForTest()
            }

            // Engaging parental restrictions MUST clear cached summaries immediately (before IO sweep).
            store.uiStateHolder.update {
                it.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG"))
            }
            store.epgGuide.rebuildEpgAndSportsIndex()
            assertTrue(
                store.epgGuide.summaryCacheSnapshotForTest().isEmpty(),
                "parental rule change must clear warm summary cache immediately",
            )

            // Repopulate under updated policy, then switch profile -> MUST clear immediately as well.
            driveUntil("repopulated summary cache under parental rules", scheduler, platform) {
                "ch-1" in store.epgGuide.summaryCacheSnapshotForTest()
            }
            store.uiStateHolder.update {
                it.copy(
                    activeProfile = UserProfileEntity(
                        id = "prof_kids",
                        name = "Kids",
                        isKidsProfile = true,
                    ),
                )
            }
            store.epgGuide.rebuildEpgAndSportsIndex()
            assertTrue(
                store.epgGuide.summaryCacheSnapshotForTest().isEmpty(),
                "profile switch must clear warm summary cache immediately",
            )
        }
}
