package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.SourceSyncPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Repeated work must be skipped while its inputs are unchanged, and redone as soon as one changes. */
class GuideAndCatalogReuseTest {

    /** Counts executions of the query that works out which sources supply each guide id. */
    private class SupplyQueryCounter(
        private val delegate: SQLiteDriver = BundledSQLiteDriver(),
    ) : SQLiteDriver by delegate {
        val runs = AtomicInteger()

        override fun open(fileName: String): SQLiteConnection {
            val connection = delegate.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = connection.prepare(sql)
                    if ("GROUP BY e.tvgIdLower, e.sourceId" !in sql) return statement
                    return object : SQLiteStatement by statement {
                        private var running = false
                        override fun step(): Boolean {
                            if (!running) {
                                running = true
                                runs.incrementAndGet()
                            }
                            return statement.step()
                        }

                        override fun reset() {
                            running = false
                            statement.reset()
                        }
                    }
                }
            }
        }
    }

    private class Fixture(
        val store: DialbirdStore,
        val db: DialbirdDatabase,
        val platform: ControllableStorePlatformHost,
        val supplyQueries: AtomicInteger,
        val savedSnapshots: List<StartupCatalogSnapshot>,
    )

    private fun withStore(block: suspend Fixture.() -> Unit) = runBlocking {
        val driver = SupplyQueryCounter()
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>().setDriver(driver).build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("guide-reuse-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        val platform = ControllableStorePlatformHost()
        val saved = CopyOnWriteArrayList<StartupCatalogSnapshot>()
        var store: DialbirdStore? = null
        try {
            val created = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { db },
                playbackEngine = StoreTestPlaybackEngine(),
                storePlatform = platform,
                sourceSyncPlatform = object : SourceSyncPlatform by JvmSourceSyncPlatform() {
                    override fun saveStartupCacheWithStats(
                        snapshot: StartupCatalogSnapshot,
                    ): Pair<Boolean, StartupCacheStats> {
                        saved += snapshot
                        return true to StartupCacheStats(exists = true)
                    }
                },
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
                mainImmediate = mainDisp,
                autoStartStartupLoads = false,
            ).also { store = it }
            withContext(mainDisp) {
                Fixture(created, db, platform, driver.runs, saved).block()
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store?.onCleared() } },
            )
            mainExec.shutdownNow()
        }
    }

    private fun source(id: String, priority: Int) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        priority = priority,
        includeSportsReplayVod = true,
    )

    private fun channel(id: String, sourceId: String = "a") = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "https://example.com/$id.ts",
        tvgId = "derby",
        tvgIdLower = "derby",
        title = "Channel $id",
        rawGroup = "Sports",
        bucket = "Sports",
        canonicalKey = id,
    )

    private fun program(sourceId: String, title: String, startSec: Long, endSec: Long) = EpgProgramEntity(
        sourceId = sourceId,
        tvgIdLower = "derby",
        startEpochSec = startSec,
        endEpochSec = endSec,
        title = title,
        normBlob = SmartChannelMapper.normalizeSearchBlob(title),
    )

    @Test
    fun guideSearchLooksUpSupplyingSourcesOnceUntilTheGuideChanges() = withStore {
        val nowSec = platform.nowMs / 1000L
        val sources = listOf(source("a", 1), source("b", 2))
        db.playlistSourceDao().upsertAll(sources)
        db.channelDao().insertBatch(listOf(channel("one")))
        db.epgProgramDao().insertBatch(
            listOf(
                program("a", "Derby Alpha Final", nowSec - 600L, nowSec + 60L),
                program("b", "Derby Beta Final", nowSec - 600L, nowSec + 7_200L),
            ),
        )
        store.mutableUiState.value = store.mutableUiState.value.copy(
            sources = sources,
            allEnabledChannels = listOf(channel("one")),
            visibleChannels = listOf(channel("one")),
        )
        suspend fun search(query: String, catchupDays: Int = 0) =
            store.searchGuidePrograms(query, includeCatchupDays = catchupDays, limit = 20).map { it.program.title }

        assertEquals(listOf("Derby Alpha Final"), search("der"))
        assertEquals(listOf("Derby Alpha Final"), search("derby"))
        assertEquals(listOf("Derby Alpha Final"), search("final"))
        assertEquals(1, supplyQueries.get())

        // The channel's own source runs out of programmes, so the other source takes over without a new lookup.
        platform.nowMs += 120_000L
        platform.elapsedMs += 120_000L
        assertEquals(listOf("Derby Beta Final"), search("derby"))
        assertEquals(1, supplyQueries.get())

        // Rows written for one channel outside a sync.
        db.epgProgramDao().insertBatch(listOf(program("a", "Derby Gamma Final", nowSec + 60L, nowSec + 7_200L)))
        store.epgGuide.invalidateSearchSupply()
        assertEquals(listOf("Derby Gamma Final"), search("derby"))
        assertEquals(2, supplyQueries.get())

        // A published guide.
        db.epgProgramDao().deleteBySource("a")
        SyncRepository.invalidateGuideProjection()
        assertEquals(listOf("Derby Beta Final"), search("derby"))
        assertEquals(3, supplyQueries.get())

        // A wider window needs more rows, and then also answers narrower ones.
        search("derby", catchupDays = 7)
        assertEquals(4, supplyQueries.get())
        assertEquals(listOf("Derby Beta Final"), search("derby"))
        assertEquals(4, supplyQueries.get())

        db.playlistSourceDao().setEnabled("b", false)
        store.mutableUiState.value = store.mutableUiState.value.copy(
            sources = listOf(sources[0], sources[1].copy(enabled = false)),
        )
        assertTrue(search("derby").isEmpty())
        assertEquals(5, supplyQueries.get())
    }

    @Test
    fun restoringExtraGuidesPublishesANewGuideRevision() {
        val exportSecrets = InMemorySecretStore().apply {
            setSecrets("a", SourceSecrets(playlistUrl = "https://provider.example.com/list.m3u"))
            setExtraEpgUrl("extra", "https://guide.example.com/guide.xml")
        }
        val backup = ConfigBackupCodec.exportJson(
            sources = listOf(source("a", 1)),
            secretProvider = exportSecrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(onboardingCompleted = true),
            includeCredentials = true,
            extraEpgSources = listOf(ExtraEpgSourceEntity(id = "extra", name = "Extra", epgUrl = "", enabled = true)),
        )
        runIsolatedStoreTest { store, db, _, _, _, _ ->
            // Its stored programmes start supplying channels as soon as the restore enables it.
            db.extraEpgSourceDao().upsert(ExtraEpgSourceEntity(id = "extra", name = "Extra", epgUrl = "", enabled = false))
            val before = SyncRepository.epgRevision.value
            store.importBackupJson(backup, allowPlaintextCredentials = true)
            assertTrue(db.extraEpgSourceDao().getById("extra")!!.enabled)
            assertTrue(SyncRepository.epgRevision.value > before)
        }
    }

    @Test
    fun channelIndexIsReusedUntilTheChannelListChanges() = withStore {
        val nowSec = platform.nowMs / 1000L
        db.playlistSourceDao().upsert(source("a", 1))
        db.channelDao().insertBatch(listOf(channel("one")))
        db.epgProgramDao().insertBatch(listOf(program("a", "Derby", nowSec - 600L, nowSec + 7_200L)))
        store.hostLifecycle.isHostForeground = true
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition {
            store.sports.catalogIndex?.channels?.let { it.size == 1 && it === store.mutableUiState.value.allEnabledChannels } == true
        })
        val first = requireNotNull(store.sports.catalogIndex)

        // Sync metadata and ranking can change while the channel list stays the same.
        store.mutableUiState.value = store.mutableUiState.value.copy(
            sources = listOf(source("a", 5).copy(lastSyncEpochSec = nowSec)),
        )
        store.epgGuide.rebuildEpgAndSportsIndex()
        assertTrue(awaitCondition { store.sports.catalogIndex?.sourcesById?.get("a")?.priority == 5 })
        assertSame(first, store.sports.catalogIndex)

        db.channelDao().insertBatch(listOf(channel("two")))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition { store.sports.catalogIndex?.channels?.size == 2 })
        assertNotSame(first, store.sports.catalogIndex)
    }

    @Test
    fun syncMetadataWritesDoNotReprocessReplays() = withStore {
        fun replay(id: String, sourceId: String, title: String) = SportsReplayEntity(
            replayId = id, sourceId = sourceId, categoryName = "NFL Replays", title = title,
            streamRef = "https://example.com/$id.mp4", addedEpochSec = 1_700_000_000L,
        )
        fun shownIds() = store.uiState.value.sportsReplays.map { it.replayId }.toSet()

        db.playlistSourceDao().upsertAll(listOf(source("a", 1), source("b", 2)))
        db.sportsReplayDao().insertBatch(
            listOf(
                replay("from-a", "a", "Texans vs Titans 2026-10-04"),
                replay("from-b", "b", "Texans vs Titans 2026-10-04"),
            ),
        )
        store.catalogProjection.observeDatabase()
        assertTrue(awaitCondition { store.catalogProjection.hasLoadedReplays && shownIds() == setOf("from-a") })
        val initial = store.sports.replaysGeneration

        for (count in 1..5) {
            db.playlistSourceDao().updateSyncMeta(
                id = "a", epochSec = count.toLong(), channelCount = count, epgCount = count, error = "",
                maxConnections = 1, expiryEpochSec = null,
            )
            assertTrue(awaitCondition {
                store.uiState.value.sources.any { it.id == "a" && it.lastSyncChannelCount == count }
            })
        }

        db.sportsReplayDao().insertBatch(listOf(replay("other", "a", "Bears vs Lions 2026-10-04")))
        assertTrue(awaitCondition { shownIds() == setOf("from-a", "other") })
        assertEquals(initial + 1, store.sports.replaysGeneration)

        db.playlistSourceDao().upsert(source("a", 9))
        assertTrue(awaitCondition { shownIds() == setOf("from-b", "other") })
        assertEquals(initial + 2, store.sports.replaysGeneration)
    }

    @Test
    fun watchingAChannelDoesNotRewriteTheStartupCacheUntilTheAppIsBackgrounded() = withStore {
        db.playlistSourceDao().upsert(source("a", 1))
        db.channelDao().insertBatch(listOf(channel("one")))
        store.catalogProjection.observeDatabase()
        assertTrue(awaitCondition(timeoutMs = 6_000L) { savedSnapshots.isNotEmpty() })
        delay(2_000L)
        val before = savedSnapshots.size

        db.recentChannelDao().upsert(RecentChannelEntity("one", lastWatchedEpochSec = 100L))
        assertTrue(awaitCondition { store.uiState.value.recentChannelIds == listOf("one") })
        delay(2_500L)
        assertEquals(before, savedSnapshots.size)

        store.onBackgroundStop()
        assertTrue(awaitCondition { savedSnapshots.lastOrNull()?.recentChannelIds == listOf("one") })
        assertEquals(before + 1, savedSnapshots.size)
    }
}
