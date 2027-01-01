package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SharedNasDvrIndex
import com.dialbird.app.recording.SharedNasRecordingEntry
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbIndexSession
import com.dialbird.app.recording.SmbPlatformTransport
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.SmbTextReadResult
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Deterministic Section 9 performance & query-count regression benchmarks:
 *
 * 1. **5,000-channel / 2-source / 100-follow EPG single-correction benchmark**:
 *    Verifies zero transient blanking across `epgRevision` bumps, exact differential equivalence
 *    against a fresh rebuild, bounded refresh duration, and immediate cache invalidation on
 *    profile switch or parental-rule changes.
 *
 * 2. **1 / 50 / 500 missing-recording progress cleanup query-count proof**:
 *    Verifies zero `getAllAcrossProfiles()` full-table scans and `O(ceil(M / 450))` batched
 *    `IN (...)` SQL execution across two profiles (`<= 4` queries for M=1 and M=50, `<= 6`
 *    queries for M=500).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EpgAndNasScaleBenchmarkTest {

    // ==================== TEST 1: 5,000-CHANNEL / 2-SOURCE / 100-FOLLOW EPG BENCHMARK ====================

    private fun emitGuideTvgIdsChangedViaCoreData(changedTvgIds: Set<String>) {
        val cls = Class.forName("com.dialbird.app.data.ingest.EpgSyncCoordinator")
        val instance = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val method = cls.declaredMethods.first {
            it.name.startsWith("emitGuideTvgIdsChanged") && it.parameterCount == 1
        }.apply { isAccessible = true }
        method.invoke(instance, changedTvgIds)
    }

    private suspend fun driveUntil(
        what: String,
        scheduler: TestCoroutineScheduler,
        platform: ControllableStorePlatformHost,
        stepMs: Long = 250L,
        maxSteps: Int = 300,
        condition: () -> Boolean,
    ) {
        repeat(maxSteps) {
            if (condition()) return
            platform.nowMs += stepMs
            platform.elapsedMs += stepMs
            scheduler.advanceTimeBy(stepMs)
            scheduler.runCurrent()
            delay(5L)
        }
        if (!condition()) fail("Timed out waiting for $what")
    }

    @Test
    fun epg5000ChannelsTwoSources100Follows_singleCorrectionHasZeroBlankingBoundedTimeAndPreservesHardInvalidation() =
        runBlocking {
            val channelCount = 5_000
            val perSourceCount = 2_500
            val followCount = 100
            val scheduler = TestCoroutineScheduler()
            val worker = StandardTestDispatcher(scheduler)
            Dispatchers.setMain(worker)
            val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
                .setDriver(BundledSQLiteDriver())
                .build()
            val scope = CoroutineScope(SupervisorJob() + worker)
            val platform = ControllableStorePlatformHost()
            val prefs = InMemoryPreferencesStore()
            val startSec = platform.nowMs / 1000L
            var store: DialbirdStore? = null

            try {
                val srcA = PlaylistSourceEntity(
                    id = "bench-src-a",
                    name = "Primary Lineup",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    priority = 0,
                )
                val srcB = PlaylistSourceEntity(
                    id = "bench-src-b",
                    name = "Secondary Lineup",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    priority = 1,
                )
                val buckets = listOf("News", "Movies", "Drama", "Kids", "Docs")
                val channels = ArrayList<ChannelEntity>(channelCount)
                val programs = ArrayList<EpgProgramEntity>(channelCount * 2)

                for (i in 0 until channelCount) {
                    val isA = i < perSourceCount
                    val srcId = if (isA) srcA.id else srcB.id
                    val idxStr = i.toString().padStart(4, '0')
                    val chId = if (isA) "ch-a-$idxStr" else "ch-b-$idxStr"
                    val tvgId = if (isA) "tvg-a-$idxStr" else "tvg-b-$idxStr"
                    val bucket = buckets[i % buckets.size]
                    channels += ChannelEntity(
                        channelId = chId,
                        sourceId = srcId,
                        streamRef = "https://example.invalid/live/$chId.ts",
                        tvgId = tvgId,
                        tvgIdLower = tvgId,
                        title = "Channel $idxStr",
                        rawGroup = bucket,
                        bucket = bucket,
                    )
                    programs += EpgProgramEntity(
                        sourceId = srcId,
                        tvgIdLower = tvgId,
                        startEpochSec = startSec - 600L,
                        endEpochSec = startSec + 7_200L,
                        title = "Now Airing $idxStr",
                    )
                    programs += EpgProgramEntity(
                        sourceId = srcId,
                        tvgIdLower = tvgId,
                        startEpochSec = startSec + 7_200L,
                        endEpochSec = startSec + 10_800L,
                        title = "Up Next $idxStr",
                    )
                }

                db.runInWriteTransaction {
                    db.playlistSourceDao().upsert(srcA)
                    db.playlistSourceDao().upsert(srcB)
                    channels.chunked(500).forEach { db.channelDao().insertBatch(it) }
                    programs.chunked(500).forEach { db.epgProgramDao().insertBatch(it) }
                }

                // Seed 100 deterministic pinned followed-programme rules spread across both sources.
                val followRules = (0 until followCount).map { idx ->
                    val targetCh = channels[(idx * 47) % channelCount]
                    FollowedProgrammeRule(
                        id = "follow-rule-$idx",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Now Airing ${((idx * 47) % channelCount).toString().padStart(4, '0')}",
                        channelId = targetCh.channelId,
                        channelName = targetCh.title,
                        notifyEnabled = true,
                        autoRecord = false,
                        createdAtEpochMs = platform.nowMs - 10_000L,
                        updatedAtEpochMs = platform.nowMs - 5_000L,
                    )
                }
                UxPreferencesStore.replaceFollowedProgrammesAll(prefs, followRules)

                val created = DialbirdStore(
                    parentScope = scope,
                    prefs = prefs,
                    dbProvider = { db },
                    playbackEngine = StoreTestPlaybackEngine(),
                    storePlatform = platform,
                    ioDispatcher = worker,
                    defaultDispatcher = worker,
                    mainImmediate = worker,
                    autoStartStartupLoads = false,
                ).also { store = it }

                created.hostLifecycle.isHostForeground = true
                created.catalogProjection.enabledChannelsById = channels.associateBy { it.channelId }
                created.uiStateHolder.update {
                    it.copy(
                        sources = listOf(srcA, srcB),
                        allEnabledChannels = channels,
                        visibleChannels = channels,
                        buckets = buckets,
                        selectedBucket = "News",
                        favoriteChannelIds = setOf("ch-a-0000", "ch-b-2500"),
                        followedProgrammes = followRules,
                    )
                }

                // Step 1: Warm the full 5,000-channel guide summary cache.
                created.epgGuide.rebuildEpgAndSportsIndex()
                driveUntil("warm 5,000-channel summary cache", scheduler, platform) {
                    created.epgGuide.summaryCacheSnapshotForTest().size == channelCount &&
                        created.uiState.value.epgByChannelId.size == channelCount &&
                        created.epgGuide.refreshTelemetry.refreshCount >= 1L
                }

                val baselineUiSummaries = created.uiState.value.epgByChannelId
                assertEquals(channelCount, baselineUiSummaries.size)
                assertEquals("Now Airing 0000", baselineUiSummaries["ch-a-0000"]?.firstOrNull()?.title)
                assertEquals("Now Airing 0042", baselineUiSummaries["ch-a-0042"]?.firstOrNull()?.title)
                assertEquals("Now Airing 4999", baselineUiSummaries["ch-b-4999"]?.firstOrNull()?.title)

                // Step 2A (Section 8): Narrow single-programme invalidation on UNFOLLOWED station ch-a-0042 (tvg-a-0042).
                val unfollowedChannelId = "ch-a-0042"
                val unfollowedTvg = "tvg-a-0042"
                val unfollowedCorrectedTitle = "Narrow Single Station Update 0042"
                val unfollowedCorrectedEndSec = startSec + 7_400L

                val observedSizes = CopyOnWriteArrayList<Int>()
                val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                collectorScope.launch {
                    created.uiState.collect { st -> observedSizes.add(st.epgByChannelId.size) }
                }
                val targetChannelId = "ch-a-0000"
                val targetTvg = "tvg-a-0000"
                val correctedTitle = "Breaking Special Report (Corrected)"
                val correctedEndSec = startSec + 7_500L
                val elapsedRefreshMs: Long
                try {
                    val existing42 = db.epgProgramDao().getOverlappingForChannel(
                        sourceId = srcA.id,
                        tvgIdLower = unfollowedTvg,
                        windowStart = startSec - 1_000L,
                        windowEnd = startSec + 1_000L,
                    )
                    assertEquals(1, existing42.size, "Expected single overlapping airing for $unfollowedTvg")
                    db.epgProgramDao().deleteByIds(existing42.map { it.id })
                    db.epgProgramDao().insertBatch(
                        listOf(
                            EpgProgramEntity(
                                sourceId = srcA.id,
                                tvgIdLower = unfollowedTvg,
                                startEpochSec = startSec - 600L,
                                endEpochSec = unfollowedCorrectedEndSec,
                                title = unfollowedCorrectedTitle,
                            ),
                        ),
                    )

                    val beforeNarrowUnfollowed = created.epgGuide.refreshTelemetry
                    val narrowStartNanos = System.nanoTime()
                    created.epgGuide.notifyGuideTvgIdsChanged(setOf(unfollowedTvg))

                    // Assertion 1: ZERO transient blanking immediately after narrow invalidation.
                    assertEquals(
                        channelCount,
                        created.epgGuide.summaryCacheSnapshotForTest().size,
                        "Summary cache must remain warm (zero blanking) immediately after narrow invalidation",
                    )

                    driveUntil("narrow single-programme unfollowed propagation", scheduler, platform) {
                        val updated = created.uiState.value.epgByChannelId[unfollowedChannelId]?.firstOrNull()
                        created.epgGuide.refreshTelemetry.refreshCount > beforeNarrowUnfollowed.refreshCount &&
                            updated?.title == unfollowedCorrectedTitle &&
                            updated.endEpochSec == unfollowedCorrectedEndSec
                    }
                    elapsedRefreshMs = (System.nanoTime() - narrowStartNanos) / 1_000_000L

                    val afterNarrowUnfollowed = created.epgGuide.refreshTelemetry
                    val unfollowedQueryDelta =
                        afterNarrowUnfollowed.totalEpgQueryCount - beforeNarrowUnfollowed.totalEpgQueryCount
                    assertTrue(
                        afterNarrowUnfollowed.lastWasNarrowInvalidation,
                        "Single-station notification must use narrow invalidation path",
                    )
                    assertEquals(
                        1,
                        afterNarrowUnfollowed.lastAffectedChannelsCount,
                        "Narrow invalidation must touch only 1 affected channel, not all 5,000",
                    )
                    assertEquals(
                        1,
                        afterNarrowUnfollowed.lastQueriedTvgIdCount,
                        "Narrow invalidation must query only 1 tvgId, not all 5,000",
                    )
                    assertTrue(
                        unfollowedQueryDelta in 1L..2L,
                        "Narrow single-station refresh must execute <= 2 SQL queries (not 6 full 900-chunk scans), got $unfollowedQueryDelta",
                    )
                    assertTrue(
                        afterNarrowUnfollowed.lastLoadedProgramRows in 1..10,
                        "Narrow single-station refresh must load <= 10 rows (not 10,000+), got ${afterNarrowUnfollowed.lastLoadedProgramRows}",
                    )
                    assertEquals(
                        0,
                        afterNarrowUnfollowed.lastFollowEvaluations,
                        "Unfollowed station update must not re-scan 100 follow rules across 5,000 channels",
                    )
                    assertTrue(
                        afterNarrowUnfollowed.lastRefreshDurationMs >= 0L,
                        "Telemetry must record non-negative refresh duration",
                    )

                    // Step 2B (Section 8): Narrow single-programme invalidation on FOLLOWED station ch-a-0000 (tvg-a-0000).
                    val existing0 = db.epgProgramDao().getOverlappingForChannel(
                        sourceId = srcA.id,
                        tvgIdLower = targetTvg,
                        windowStart = startSec - 1_000L,
                        windowEnd = startSec + 1_000L,
                    )
                    assertEquals(1, existing0.size, "Expected single overlapping airing for $targetTvg")
                    db.epgProgramDao().deleteByIds(existing0.map { it.id })
                    db.epgProgramDao().insertBatch(
                        listOf(
                            EpgProgramEntity(
                                sourceId = srcA.id,
                                tvgIdLower = targetTvg,
                                startEpochSec = startSec - 600L,
                                endEpochSec = correctedEndSec,
                                title = correctedTitle,
                            ),
                        ),
                    )

                    val beforeNarrowFollowed = created.epgGuide.refreshTelemetry
                    created.epgGuide.notifyGuideTvgIdsChanged(setOf(targetTvg))

                    driveUntil("narrow single-programme followed propagation", scheduler, platform) {
                        val updated = created.uiState.value.epgByChannelId[targetChannelId]?.firstOrNull()
                        created.epgGuide.refreshTelemetry.refreshCount > beforeNarrowFollowed.refreshCount &&
                            updated?.title == correctedTitle &&
                            updated.endEpochSec == correctedEndSec
                    }

                    val afterNarrowFollowed = created.epgGuide.refreshTelemetry
                    val followedQueryDelta =
                        afterNarrowFollowed.totalEpgQueryCount - beforeNarrowFollowed.totalEpgQueryCount
                    assertTrue(afterNarrowFollowed.lastWasNarrowInvalidation)
                    assertEquals(1, afterNarrowFollowed.lastAffectedChannelsCount)
                    assertEquals(1, afterNarrowFollowed.lastQueriedTvgIdCount)
                    assertTrue(
                        followedQueryDelta in 1L..2L,
                        "Followed narrow refresh must execute <= 2 SQL queries, got $followedQueryDelta",
                    )
                    assertTrue(
                        afterNarrowFollowed.lastLoadedProgramRows in 1..10,
                        "Followed narrow refresh must load <= 10 rows, got ${afterNarrowFollowed.lastLoadedProgramRows}",
                    )
                    assertEquals(
                        1,
                        afterNarrowFollowed.lastFollowEvaluations,
                        "Follow evaluation on narrow update to a followed station must execute exactly once",
                    )
                    assertTrue(afterNarrowFollowed.lastRefreshDurationMs >= 0L)
                    // Step 2C (C-H4 & C-H5): Verify SyncRepository listener wiring and concurrent full-revision bump.
                    val existing99 = db.epgProgramDao().getOverlappingForChannel(
                        sourceId = srcA.id,
                        tvgIdLower = "tvg-a-0099",
                        windowStart = startSec - 1_000L,
                        windowEnd = startSec + 1_000L,
                    )
                    assertEquals(1, existing99.size)
                    db.epgProgramDao().deleteByIds(existing99.map { it.id })
                    db.epgProgramDao().insertBatch(
                        listOf(
                            EpgProgramEntity(
                                sourceId = srcA.id,
                                tvgIdLower = "tvg-a-0099",
                                startEpochSec = startSec - 600L,
                                endEpochSec = startSec + 7_600L,
                                title = "Listener Wired Update 0099",
                            ),
                        ),
                    )
                    val beforeListener = created.epgGuide.refreshTelemetry
                    created.epgGuide.attachGuideInvalidationListener()
                    // Step 2C.1 (C-H4): Drive narrow update end-to-end through SyncRepository's registered listener.
                    emitGuideTvgIdsChangedViaCoreData(setOf("tvg-a-0099"))
                    driveUntil("SyncRepository listener narrow update 0099", scheduler, platform) {
                        val u99 = created.uiState.value.epgByChannelId["ch-a-0099"]?.firstOrNull()
                        created.epgGuide.refreshTelemetry.refreshCount > beforeListener.refreshCount &&
                            u99?.title == "Listener Wired Update 0099"
                    }
                    assertTrue(
                        created.epgGuide.refreshTelemetry.lastWasNarrowInvalidation,
                        "SyncRepository listener narrow update must take narrow path when epgRevision is unchanged",
                    )
                    // Step 2C.2 (C-H5): Trigger concurrent full revision bump + listener narrow emission.
                    val beforeConcurrentBump = created.epgGuide.refreshTelemetry
                    val existing100 = db.epgProgramDao().getOverlappingForChannel(
                        sourceId = srcA.id,
                        tvgIdLower = "tvg-a-0100",
                        windowStart = startSec - 1_000L,
                        windowEnd = startSec + 1_000L,
                    )
                    assertEquals(1, existing100.size)
                    db.epgProgramDao().deleteByIds(existing100.map { it.id })
                    db.epgProgramDao().insertBatch(
                        listOf(
                            EpgProgramEntity(
                                sourceId = srcA.id,
                                tvgIdLower = "tvg-a-0100",
                                startEpochSec = startSec - 600L,
                                endEpochSec = startSec + 7_700L,
                                title = "Concurrent Full Bump 0100",
                            ),
                        ),
                    )
                    SyncRepository.invalidateGuideProjection()
                    emitGuideTvgIdsChangedViaCoreData(setOf("tvg-a-0099"))
                    driveUntil("concurrent full revision bump beats narrow path", scheduler, platform) {
                        val u99 = created.uiState.value.epgByChannelId["ch-a-0099"]?.firstOrNull()
                        val u100 = created.uiState.value.epgByChannelId["ch-a-0100"]?.firstOrNull()
                        created.epgGuide.refreshTelemetry.refreshCount > beforeConcurrentBump.refreshCount &&
                            u99?.title == "Listener Wired Update 0099" &&
                            u100?.title == "Concurrent Full Bump 0100"
                    }
                    assertFalse(
                        created.epgGuide.refreshTelemetry.lastWasNarrowInvalidation,
                        "Concurrent epgRevision bump MUST force full warm refresh instead of swallowing revision on narrow path",
                    )
                    created.epgGuide.detachGuideInvalidationListener()
                } finally {
                    collectorScope.cancel()
                }

                // Assertion 1b: UI state NEVER transiently shrank below 5,000 entries during narrow refreshes.
                assertTrue(
                    observedSizes.isNotEmpty() && observedSizes.all { it == channelCount },
                    "UI epgByChannelId must never blank or shrink during single-correction refresh; min=${observedSizes.minOrNull()}",
                )

                // Assertion 2: Bounded recomputation & exact differential equivalence vs clean rebuild.
                assertTrue(
                    elapsedRefreshMs < 20_000L,
                    "5,000-channel single-correction refresh exceeded deterministic bound: ${elapsedRefreshMs}ms",
                )
                val refreshedSummaries = created.uiState.value.epgByChannelId
                assertEquals(channelCount, refreshedSummaries.size)
                assertEquals(unfollowedCorrectedTitle, refreshedSummaries[unfollowedChannelId]?.firstOrNull()?.title)
                assertEquals(unfollowedCorrectedEndSec, refreshedSummaries[unfollowedChannelId]?.firstOrNull()?.endEpochSec)
                assertEquals(correctedTitle, refreshedSummaries[targetChannelId]?.firstOrNull()?.title)
                assertEquals(correctedEndSec, refreshedSummaries[targetChannelId]?.firstOrNull()?.endEpochSec)
                for (ch in channels) {
                    if (ch.channelId == targetChannelId ||
                        ch.channelId == unfollowedChannelId ||
                        ch.channelId == "ch-a-0099" ||
                        ch.channelId == "ch-a-0100"
                    ) continue
                    assertEquals(
                        baselineUiSummaries[ch.channelId]?.map { it.title to it.endEpochSec },
                        refreshedSummaries[ch.channelId]?.map { it.title to it.endEpochSec },
                        "Unaffected channel ${ch.channelId} must remain identical after single-airing correction",
                    )
                }

                // Differential check against a full cold cache rebuild:
                created.epgGuide.clearSummaryCache()
                created.epgGuide.rebuildEpgAndSportsIndex()
                driveUntil("differential cold rebuild of 5,000 channels", scheduler, platform) {
                    created.epgGuide.summaryCacheSnapshotForTest().size == channelCount
                }
                val coldSnapshot = created.epgGuide.summaryCacheSnapshotForTest()
                assertEquals(
                    refreshedSummaries.mapValues { (_, list) -> list.map { it.title to it.endEpochSec } },
                    coldSnapshot.mapValues { (_, list) -> list.map { it.title to it.endEpochSec } },
                    "Incremental warm refresh result must match a cold rebuild identically",
                )

                // Assertion 3: Full invalidation preserved immediately on parental rule change and profile switch.
                created.uiStateHolder.update {
                    it.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG"))
                }
                created.epgGuide.rebuildEpgAndSportsIndex()
                assertTrue(
                    created.epgGuide.summaryCacheSnapshotForTest().isEmpty(),
                    "Parental rule change must immediately clear warm 5,000-channel summary cache",
                )

                driveUntil("repopulated cache under parental rules", scheduler, platform) {
                    created.epgGuide.summaryCacheSnapshotForTest().isNotEmpty()
                }
                created.uiStateHolder.update {
                    it.copy(
                        activeProfile = UserProfileEntity(
                            id = "prof_kids_bench",
                            name = "Kids Benchmark",
                            isKidsProfile = true,
                        ),
                    )
                }
                created.epgGuide.rebuildEpgAndSportsIndex()
                assertTrue(
                    created.epgGuide.summaryCacheSnapshotForTest().isEmpty(),
                    "Profile switch must immediately clear warm summary cache",
                )
            } finally {
                store?.onCleared()
                closeDatabaseAfterVirtualWork(scope, scheduler, db)
                Dispatchers.resetMain()
            }
        }

    // ==================== TEST 2: 1 / 50 / 500 MISSING-RECORDING PROGRESS CLEANUP QUERY-COUNT PROOF ====================

    private class CountingSQLiteDriver(
        private val delegate: SQLiteDriver = BundledSQLiteDriver(),
    ) : SQLiteDriver by delegate {
        val executedSql = CopyOnWriteArrayList<String>()

        override fun open(fileName: String): SQLiteConnection {
            val raw = delegate.open(fileName)
            return object : SQLiteConnection by raw {
                override fun prepare(sql: String): SQLiteStatement {
                    executedSql.add(sql)
                    return raw.prepare(sql)
                }
            }
        }
    }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class CapturingDvrHost : DvrHost {
        val deletedProgress = CopyOnWriteArrayList<Triple<String, String, Long>>()
        override fun openSettings() = Unit
        override fun refreshActiveConfiguredSecrets() = Unit
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
        override suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long) = ""
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
            profile: UserProfileEntity,
        ) = true
        override fun catalogIndex(): CatalogIndex = CatalogIndex.EMPTY
        override fun recordProgressDeleted(profileId: String, itemKey: String, previousUpdatedAtMs: Long) {
            deletedProgress.add(Triple(profileId, itemKey, previousUpdatedAtMs))
        }
    }

    private class StubDvrPlatform : DvrPlatform {
        override fun putDvrPadding(pre: Int, post: Int) = Unit
        override fun putCommercialSkipMode(mode: CommercialSkipMode) = Unit
        override fun putCommercialJumpSec(sec: Int) = Unit
        override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int) = item
        override fun stopRecordingService(recordingId: String) = Unit
        override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean) = RecordingRemoveResult.Removed
        override fun clearSafTreeUri() = Unit
        override fun isSafTreeWritable(treeUri: String) = true
        override fun persistSafTreeUri(treeUri: String) = true
        override fun saveSafTreeUri(treeUri: String) = Unit
        override fun describeConfiguredTree(): String? = null
        override fun resolvePlaybackUris(item: Recording): List<String> = emptyList()
        override fun isChasePlayReady(item: Recording) = true
        override fun testSmbConnection(config: SmbDvrConfig) = SmbTestResult(ok = true, encrypted = true)
    }

    private class StubSmbSecrets(private var cfg: SmbDvrConfig) : SmbDvrSecretStore {
        override fun getSmbDvrConfig() = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cfg = SmbDvrConfig() }
    }

    private object StubStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = key.name
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class StubIndexSmbTransport(
        private val indexJson: String,
    ) : SmbPlatformTransport {
        override fun testConnection(config: SmbDvrConfig) = SmbTestResult(ok = true, encrypted = true)
        override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String) = SmbDeleteResult.Deleted
        override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String) = SmbSizeResult.Found(4_096_000L)
        override fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult =
            if (relativePath.endsWith(SmbSharedDvrIndex.INDEX_FILE_NAME, ignoreCase = true)) {
                SmbTextReadResult.Found(indexJson)
            } else {
                SmbTextReadResult.NotFound
            }
        override fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String) = true
        override fun withExclusiveIndexLockSession(
            config: SmbDvrConfig,
            lockRelativePath: String,
            maxAttempts: Int,
            block: (SmbIndexSession) -> Boolean,
        ): Boolean = block(
            object : SmbIndexSession {
                override fun readTextFileResult(cleanPath: String, maxBytes: Int) =
                    this@StubIndexSmbTransport.readTextFileResult(config, cleanPath, maxBytes)
                override fun writeTextFileAtomic(cleanPath: String, content: String) = true
            },
        )
    }

    private fun setSmbTestTransport(transport: SmbPlatformTransport?) {
        val setter = SmbRecordingStorage::class.java.methods
            .firstOrNull { it.name.startsWith("setTestTransportOverride") && it.parameterCount == 1 }
        if (setter != null) {
            setter.invoke(SmbRecordingStorage, transport)
        } else {
            val field = SmbRecordingStorage::class.java.getDeclaredField("testTransportOverride")
            field.isAccessible = true
            field.set(null, transport)
        }
    }

    private suspend fun awaitNasSyncIdle(parent: CoroutineScope, controller: DvrController, ui: FakeUi) {
        val existingJobs = parent.coroutineContext[Job]?.children?.flatMap { it.children }?.toSet().orEmpty()
        controller.syncSharedNasDvrLibrary(silent = true)
        val launched = parent.coroutineContext[Job]?.children?.flatMap { it.children }
            ?.filter { it !in existingJobs }
            .orEmpty()
        withTimeout(15_000L) {
            launched.forEach { it.join() }
            while (ui.value.isSyncingNasLibrary) {
                delay(10L)
            }
        }
    }

    private fun runNasCleanupScaleTrial(
        deletedCount: Int,
        survivingCount: Int,
        maxAllowedProgressQueries: Int,
    ) = runBlocking {
        val smbConfig = SmbDvrConfig(
            enabled = true,
            host = "192.168.1.50",
            share = "dvr",
            subdir = "tv",
            username = "demo",
            password = "pw",
        )
        val targetId = checkNotNull(SmbRecordingStorage.computeTargetId(smbConfig))
        val totalRecordings = deletedCount + survivingCount
        val recIds = (0 until totalRecordings).map { idx ->
            "00000000-0000-4000-8000-${idx.toString().padStart(12, '0')}"
        }
        val deletedIds = recIds.take(deletedCount)
        val survivingIds = recIds.drop(deletedCount)
        val baseStartMs = 1_700_000_000_000L
        val updatedAtMs = 1_700_009_000_000L

        val survivingEntries = survivingIds.mapIndexed { idx, id ->
            SharedNasRecordingEntry(
                id = id,
                title = "Surviving Recording $idx",
                channelTitle = "Shared NAS",
                startMs = baseStartMs + idx * 1_000L,
                endMs = baseStartMs + idx * 1_000L + 3_600_000L,
                status = Recording.COMPLETE,
                fileName = "rec_$id.ts",
                updatedAtMs = updatedAtMs,
            )
        }
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = updatedAtMs,
            complete = true,
            entries = survivingEntries,
            deletedIds = deletedIds.associateWith { updatedAtMs },
        )

        val driver = CountingSQLiteDriver()
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(driver)
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("nas-scale-m$deletedCount")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val ui = FakeUi()
        val host = CapturingDvrHost()
        var controller: DvrController? = null
        setSmbTestTransport(StubIndexSmbTransport(SmbSharedDvrIndex.encodeIndex(index)))

        try {
            val c = DvrController(
                parent = parent,
                ui = ui,
                host = host,
                platform = StubDvrPlatform(),
                secretStore = StubSmbSecrets(smbConfig),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = StubStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { 1_700_010_000_000L },
            ).also { controller = it }

            // Seed recordings and 2-profile cross-profile playback_progress rows (>= 600 rows total).
            val recordings = recIds.mapIndexed { idx, id ->
                Recording(
                    id = id,
                    channelId = "${Recording.NAS_SHARED_SOURCE_ID}:$id",
                    sourceId = Recording.NAS_SHARED_SOURCE_ID,
                    channelTitle = "Shared NAS",
                    groupKey = "News",
                    feedKey = "news",
                    title = "Recording $idx",
                    startMs = baseStartMs + idx * 1_000L,
                    endMs = baseStartMs + idx * 1_000L + 3_600_000L,
                    status = Recording.COMPLETE,
                    smbRelativePath = "tv\\rec_$id.ts",
                    smbTargetId = targetId,
                    originDevice = "LivingRoomTV",
                )
            }
            val progressRows = ArrayList<PlaybackProgressEntity>(totalRecordings * 2)
            for ((idx, id) in recIds.withIndex()) {
                val key = PlaybackProgressEntity.buildKey("recording", id)
                progressRows += PlaybackProgressEntity(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = key,
                    itemType = "recording",
                    itemId = id,
                    title = "Default Progress $idx",
                    positionMs = 60_000L + idx * 100L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = 1_700_005_000_000L,
                )
                progressRows += PlaybackProgressEntity(
                    profileId = "prof_kids",
                    itemKey = key,
                    itemType = "recording",
                    itemId = id,
                    title = "Kids Progress $idx",
                    positionMs = 120_000L + idx * 100L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = 1_700_005_500_000L,
                )
            }
            assertTrue(progressRows.size >= 600, "Trial M=$deletedCount must seed >= 600 cross-profile progress rows")

            db.runInWriteTransaction {
                recordings.forEach { db.recordingDao().upsert(it) }
                progressRows.chunked(500).forEach { db.playbackProgressDao().upsertAll(it) }
            }

            // Reset SQL trace right before syncSharedNasDvrLibrary so only cleanup queries are measured.
            driver.executedSql.clear()
            awaitNasSyncIdle(parent, c, ui)

            val progressQueries = driver.executedSql.filter { sql ->
                sql.contains("playback_progress", ignoreCase = true)
            }
            val fullTableScans = progressQueries.filter { sql ->
                sql.contains("SELECT", ignoreCase = true) &&
                    !sql.contains("WHERE itemKey IN", ignoreCase = true)
            }

            // Assertion 1: ZERO full-table scans (`getAllAcrossProfiles`) against playback_progress.
            assertTrue(
                fullTableScans.isEmpty(),
                "[M=$deletedCount] Must execute ZERO full-table scans on playback_progress, saw: $fullTableScans",
            )

            // Assertion 2: Query count scales strictly as O(ceil(M / 450)) batched IN(...) queries.
            val expectedMinBatchedQueries = 2 * ((deletedCount + 449) / 450)
            assertTrue(
                progressQueries.size in expectedMinBatchedQueries..maxAllowedProgressQueries,
                "[M=$deletedCount] Expected $expectedMinBatchedQueries..$maxAllowedProgressQueries batched " +
                    "playback_progress queries, observed ${progressQueries.size}: $progressQueries",
            )

            // Assertion 3: All 2 profiles' progress for confirmed-deleted recordings removed cleanly;
            // surviving recordings' progress across BOTH profiles remains untouched.
            assertEquals(
                deletedCount * 2,
                host.deletedProgress.size,
                "[M=$deletedCount] Expected tombstones for all ${deletedCount * 2} deleted cross-profile rows",
            )
            assertNull(db.recordingDao().find(deletedIds.first()))
            assertNull(db.recordingDao().find(deletedIds.last()))
            assertTrue(
                db.playbackProgressDao()
                    .getByKeyAllProfiles(PlaybackProgressEntity.buildKey("recording", deletedIds.first()))
                    .isEmpty(),
                "[M=$deletedCount] First deleted recording must have zero remaining progress rows",
            )
            assertTrue(
                db.playbackProgressDao()
                    .getByKeyAllProfiles(PlaybackProgressEntity.buildKey("recording", deletedIds.last()))
                    .isEmpty(),
                "[M=$deletedCount] Last deleted recording must have zero remaining progress rows",
            )

            val sampleSurvivor = survivingIds.first()
            assertNotNull(db.recordingDao().find(sampleSurvivor), "[M=$deletedCount] Surviving recording must stay")
            val survivorProgress = db.playbackProgressDao()
                .getByKeyAllProfiles(PlaybackProgressEntity.buildKey("recording", sampleSurvivor))
            assertEquals(
                2,
                survivorProgress.size,
                "[M=$deletedCount] Both profiles' progress for surviving recording must remain intact",
            )
            assertEquals(
                survivingCount * 2,
                db.playbackProgressDao().getAllAcrossProfiles().size,
                "[M=$deletedCount] Total remaining playback_progress rows across both profiles must equal ${survivingCount * 2}",
            )
        } finally {
            setSmbTestTransport(null)
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    @Test
    fun nasMissingRecordingProgressCleanup_scalesAsBatchedOCeilMOver450For1And50And500Deletions() {
        // M = 1 (with 300 surviving -> 602 cross-profile rows): ceil(1/450)=1 -> 2 batched queries (<= 4)
        runNasCleanupScaleTrial(deletedCount = 1, survivingCount = 300, maxAllowedProgressQueries = 4)

        // M = 50 (with 300 surviving -> 700 cross-profile rows): ceil(50/450)=1 -> 2 batched queries (<= 4)
        runNasCleanupScaleTrial(deletedCount = 50, survivingCount = 300, maxAllowedProgressQueries = 4)

        // M = 500 (with 50 surviving -> 1,100 cross-profile rows): ceil(500/450)=2 -> 4 batched queries (<= 6)
        runNasCleanupScaleTrial(deletedCount = 500, survivingCount = 50, maxAllowedProgressQueries = 6)
    }
}
