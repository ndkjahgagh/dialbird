package com.dialbird.app.vm

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.newDaemonSingleThreadDispatcher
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
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent D03 & Section 9 Perf regression tests for [com.dialbird.app.vm.dvr.LocalDvrDelegate]:
 * - Capacity-evicted (`complete = false`) shared recordings whose `.ts` still exists on NAS retain
 *   both their cache row and ALL profiles' bookmarks.
 * - Mixed-case UUIDs match canonically without false deletions or redundant probes.
 * - Unreachable SMB shares never wipe shared cache rows or cross-profile bookmarks.
 * - Confirmed peer explicit deletions (`deletedIds`) and SMB `NotFound` clean up progress via
 *   batched `itemKey IN (...)` queries with ZERO `getAllAcrossProfiles()` full-table scans.
 */
class D03LocalDvrOmissionAndBatchCleanupTest {

    private class TracingSQLiteDriver(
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

    private class RecordingDvrHost : DvrHost {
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
        override fun setSmbDvrConfig(config: SmbDvrConfig) {
            cfg = config
        }
        override fun clearSmbDvrConfig() {
            cfg = SmbDvrConfig()
        }
    }

    private object StubStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = key.name
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class FakeSmbTransport(
        private val indexJson: String,
        private val sizeByPath: (String) -> SmbSizeResult,
    ) : SmbPlatformTransport {
        val probedPaths = CopyOnWriteArrayList<String>()

        override fun testConnection(config: SmbDvrConfig) = SmbTestResult(ok = true, encrypted = true)
        override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String) = SmbDeleteResult.Deleted
        override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult {
            probedPaths.add(relativePath)
            return sizeByPath(relativePath)
        }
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
                    this@FakeSmbTransport.readTextFileResult(config, cleanPath, maxBytes)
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

    private val smbConfig = SmbDvrConfig(
        enabled = true,
        host = "192.168.1.50",
        share = "dvr",
        subdir = "tv",
        username = "demo",
        password = "pw",
    )

    private fun sharedRow(id: String, fileName: String, targetId: String, title: String) = Recording(
        id = id,
        channelId = "${Recording.NAS_SHARED_SOURCE_ID}:$id",
        sourceId = Recording.NAS_SHARED_SOURCE_ID,
        channelTitle = "Shared NAS",
        groupKey = "News",
        feedKey = "news",
        title = title,
        startMs = 1_700_000_000_000L,
        endMs = 1_700_003_600_000L,
        status = Recording.COMPLETE,
        smbRelativePath = "tv\\$fileName",
        smbTargetId = targetId,
        originDevice = "LivingRoomTV",
    )

    private fun bookmark(profileId: String, recId: String, posMs: Long) = PlaybackProgressEntity(
        profileId = profileId,
        itemKey = PlaybackProgressEntity.buildKey("recording", recId),
        itemType = "recording",
        itemId = recId,
        title = "Bookmark $recId",
        positionMs = posMs,
        durationMs = 3_600_000L,
        updatedAtEpochMs = 1_700_005_000_000L,
    )

    private fun withDvrEnv(
        transport: FakeSmbTransport,
        block: suspend (CoroutineScope, DvrController, DialbirdDatabase, FakeUi, RecordingDvrHost, TracingSQLiteDriver, String) -> Unit,
    ) = runBlocking {
        val driver = TracingSQLiteDriver()
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(driver)
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("d03-local-dvr-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val ui = FakeUi()
        val host = RecordingDvrHost()
        val targetId = checkNotNull(SmbRecordingStorage.computeTargetId(smbConfig))
        var controller: DvrController? = null
        setSmbTestTransport(transport)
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
            block(parent, c, db, ui, host, driver, targetId)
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

    private suspend fun awaitNasSyncIdle(parent: CoroutineScope, controller: DvrController, ui: FakeUi) {
        val existingJobs = parent.coroutineContext[Job]?.children?.flatMap { it.children }?.toSet().orEmpty()
        controller.syncSharedNasDvrLibrary(silent = true)
        val launched = parent.coroutineContext[Job]?.children?.flatMap { it.children }
            ?.filter { it !in existingJobs }
            .orEmpty()
        withTimeout(10_000L) {
            launched.forEach { it.join() }
            while (ui.value.isSyncingNasLibrary) {
                delay(10L)
            }
        }
    }

    @Test
    fun evictedSharedRecordingWithFilePresentAndMixedCaseUuidPreserveAllProfileBookmarks() {
        val evictedId = "11111111-1111-4111-8111-111111111111"
        val mixedCaseLocalId = "22222222-2222-4222-8222-222222222222".uppercase()
        val mixedCaseIndexId = "22222222-2222-4222-8222-222222222222"
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = 1_700_009_000_000L,
            complete = false, // 501st entry evicted oldest entry
            entries = listOf(
                SharedNasRecordingEntry(
                    id = mixedCaseIndexId,
                    title = "Mixed Case Recording",
                    channelTitle = "Shared NAS",
                    startMs = 1_700_000_000_000L,
                    endMs = 1_700_003_600_000L,
                    status = Recording.COMPLETE,
                    fileName = "mixed.ts",
                    updatedAtMs = 1_700_009_000_000L,
                ),
            ),
            deletedIds = emptyMap(),
        )
        val transport = FakeSmbTransport(SmbSharedDvrIndex.encodeIndex(index)) { rel ->
            if (rel.endsWith("evicted.ts", ignoreCase = true)) SmbSizeResult.Found(4_096_000L)
            else SmbSizeResult.NotFound
        }
        withDvrEnv(transport) { parent, c, db, ui, host, _, targetId ->
            db.recordingDao().upsert(sharedRow(evictedId, "evicted.ts", targetId, "Evicted 501st"))
            db.recordingDao().upsert(sharedRow(mixedCaseLocalId, "mixed.ts", targetId, "Mixed Case Recording"))
            db.playbackProgressDao().upsertAll(
                listOf(
                    bookmark(UserProfileEntity.DEFAULT_ID, evictedId, 120_000L),
                    bookmark("prof_kids", evictedId, 240_000L),
                    bookmark(UserProfileEntity.DEFAULT_ID, mixedCaseLocalId, 300_000L),
                    bookmark("prof_kids", mixedCaseLocalId, 420_000L),
                ),
            )

            awaitNasSyncIdle(parent, c, ui)

            assertNotNull(db.recordingDao().find(evictedId), "evicted shared recording with existing file must stay")
            assertEquals(
                120_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", evictedId), UserProfileEntity.DEFAULT_ID)?.positionMs,
                "default profile bookmark for evicted recording must be preserved",
            )
            assertEquals(
                240_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", evictedId), "prof_kids")?.positionMs,
                "second profile bookmark for evicted recording must be preserved",
            )
            assertNotNull(db.recordingDao().find(mixedCaseLocalId), "mixed-case UUID local row must match canonically")
            assertEquals(
                300_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", mixedCaseLocalId), UserProfileEntity.DEFAULT_ID)?.positionMs,
            )
            assertEquals(
                420_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", mixedCaseLocalId), "prof_kids")?.positionMs,
            )
            assertTrue(
                transport.probedPaths.none { it.endsWith("mixed.ts", ignoreCase = true) },
                "canonical UUID match must NOT probe mixed.ts",
            )
            assertTrue(host.deletedProgress.isEmpty(), "no progress deletion tombstones may be emitted")
        }
    }

    @Test
    fun unreachableShareOnOmissionPreservesRowAndAllProfileBookmarks() {
        val omittedId = "33333333-3333-4333-8333-333333333333"
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = 1_700_009_000_000L,
            complete = false,
            entries = emptyList(),
            deletedIds = emptyMap(),
        )
        val transport = FakeSmbTransport(SmbSharedDvrIndex.encodeIndex(index)) { SmbSizeResult.Unreachable }
        withDvrEnv(transport) { parent, c, db, ui, host, _, targetId ->
            db.recordingDao().upsert(sharedRow(omittedId, "omitted.ts", targetId, "Unreachable Share Row"))
            db.playbackProgressDao().upsertAll(
                listOf(
                    bookmark(UserProfileEntity.DEFAULT_ID, omittedId, 90_000L),
                    bookmark("prof_kids", omittedId, 180_000L),
                ),
            )

            awaitNasSyncIdle(parent, c, ui)

            assertNotNull(db.recordingDao().find(omittedId), "unreachable share must retain shared cache row")
            assertEquals(
                90_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", omittedId), UserProfileEntity.DEFAULT_ID)?.positionMs,
            )
            assertEquals(
                180_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", omittedId), "prof_kids")?.positionMs,
            )
            assertTrue(host.deletedProgress.isEmpty())
        }
    }

    @Test
    fun confirmedExplicitDeleteAndSmbNotFoundDeleteProgressViaBatchedQueryWithoutFullTableScan() {
        val explicitDeletedId = "44444444-4444-4444-8444-444444444444"
        val notFoundId = "55555555-5555-4555-8555-555555555555"
        val keptId = "99999999-9999-4999-8999-999999999999"
        val index = SharedNasDvrIndex(
            version = 1,
            updatedAtMs = 1_700_009_000_000L,
            complete = true,
            entries = listOf(
                SharedNasRecordingEntry(
                    id = keptId,
                    title = "Still Present",
                    channelTitle = "Shared NAS",
                    startMs = 1_700_000_000_000L,
                    endMs = 1_700_003_600_000L,
                    status = Recording.COMPLETE,
                    fileName = "kept.ts",
                    updatedAtMs = 1_700_009_000_000L,
                ),
            ),
            // Uppercase tombstone key validates canonical UUID matching on deletedIds.
            deletedIds = mapOf(explicitDeletedId.uppercase() to 1_700_009_000_000L),
        )
        val rawJsonWithUpperDeletedKey = SmbSharedDvrIndex.encodeIndex(index)
            .replace(explicitDeletedId, explicitDeletedId.uppercase())
        val transport = FakeSmbTransport(rawJsonWithUpperDeletedKey) { rel ->
            if (rel.endsWith("notfound.ts", ignoreCase = true)) SmbSizeResult.NotFound
            else SmbSizeResult.Found(1_000_000L)
        }
        withDvrEnv(transport) { parent, c, db, ui, host, driver, targetId ->
            db.recordingDao().upsert(sharedRow(explicitDeletedId, "explicit.ts", targetId, "Peer Deleted"))
            db.recordingDao().upsert(sharedRow(notFoundId, "notfound.ts", targetId, "Missing On Nas"))
            db.recordingDao().upsert(sharedRow(keptId, "kept.ts", targetId, "Still Present"))
            db.playbackProgressDao().upsertAll(
                listOf(
                    bookmark(UserProfileEntity.DEFAULT_ID, explicitDeletedId, 50_000L),
                    bookmark("prof_kids", explicitDeletedId, 60_000L),
                    bookmark(UserProfileEntity.DEFAULT_ID, notFoundId, 70_000L),
                    bookmark("prof_kids", notFoundId, 80_000L),
                    bookmark(UserProfileEntity.DEFAULT_ID, keptId, 95_000L),
                ),
            )
            driver.executedSql.clear()

            awaitNasSyncIdle(parent, c, ui)

            assertNull(db.recordingDao().find(explicitDeletedId), "peer explicitly deleted row must be removed")
            assertNull(db.recordingDao().find(notFoundId), "SMB NotFound row must be removed")
            assertNotNull(db.recordingDao().find(keptId), "present row must remain")

            assertTrue(
                db.playbackProgressDao().getByKeyAllProfiles(PlaybackProgressEntity.buildKey("recording", explicitDeletedId)).isEmpty(),
                "all profiles' bookmarks for peer-deleted recording must be removed",
            )
            assertTrue(
                db.playbackProgressDao().getByKeyAllProfiles(PlaybackProgressEntity.buildKey("recording", notFoundId)).isEmpty(),
                "all profiles' bookmarks for NotFound recording must be removed",
            )
            assertEquals(
                95_000L,
                db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("recording", keptId), UserProfileEntity.DEFAULT_ID)?.positionMs,
                "unrelated recording bookmark must remain intact",
            )
            assertEquals(4, host.deletedProgress.size, "all 4 confirmed deleted profile bookmarks must emit tombstones")
            assertTrue(
                transport.probedPaths.none { it.endsWith("explicit.ts", ignoreCase = true) },
                "peer explicit deletion tombstone must not require an SMB size probe",
            )

            // Section 9 Perf: verify zero O(M*N) full-table scans (`getAllAcrossProfiles`) and batched IN(...) usage.
            val fullScans = driver.executedSql.filter { sql ->
                sql.contains("FROM playback_progress", ignoreCase = true) &&
                    sql.contains("itemType != 'dispatcharr_dvr'", ignoreCase = true)
            }
            assertTrue(fullScans.isEmpty(), "must never run getAllAcrossProfiles() during NAS sync, saw: $fullScans")
            assertTrue(
                driver.executedSql.any { sql ->
                    sql.contains("SELECT * FROM playback_progress WHERE itemKey IN", ignoreCase = true)
                },
                "must batch-read confirmed deleted progress via getByKeysAllProfiles",
            )
            assertTrue(
                driver.executedSql.any { sql ->
                    sql.contains("DELETE FROM playback_progress WHERE itemKey IN", ignoreCase = true)
                },
                "must batch-delete confirmed deleted progress via deleteByKeysAllProfiles",
            )
        }
    }
}
