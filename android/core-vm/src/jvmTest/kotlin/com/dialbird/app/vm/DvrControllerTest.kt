package com.dialbird.app.vm

import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.MainUiState
import com.dialbird.app.PendingForceRemoveRecording
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.DvrScheduleRejectedException
import com.dialbird.app.vm.core.DvrScheduleUnavailableException
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.dvr.RecurringSchedule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DvrControllerTest {
    private val dispatcher = StandardTestDispatcher()
    private val trackedOkClients = java.util.concurrent.CopyOnWriteArrayList<okhttp3.OkHttpClient>()

    private fun trackOkClient(client: okhttp3.OkHttpClient): okhttp3.OkHttpClient =
        client.also { trackedOkClients.add(it) }

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        trackedOkClients.forEach { it.shutdownForTest() }
        trackedOkClients.clear()
        Dispatchers.resetMain()
    }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : DvrHost {
        var settingsOpened = 0
        var secretsRefreshed = 0
        var allows = true
        var blockedIds: Set<String> = emptySet()
        val raw = mutableMapOf<String, ChannelEntity>()
        override fun openSettings() { settingsOpened++ }
        override fun refreshActiveConfiguredSecrets() { secretsRefreshed++ }
        override fun resolveAuthoritativeChannel(channel: ChannelEntity) = raw[channel.channelId] ?: channel
        var broadcastRating: () -> String = { "" }
        override suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long) = broadcastRating()
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
            profile: UserProfileEntity,
        ) = allows && channel.channelId !in blockedIds
        override fun catalogIndex() = com.dialbird.app.store.CatalogIndex(raw.values.toList())
    }

    private class FakePlatform : DvrPlatform {
        var padding: Pair<Int, Int>? = null
        var skipMode: CommercialSkipMode? = null
        var jumpSec: Int? = null
        val scheduled = mutableListOf<Triple<Recording, Int, Int>>()
        var scheduleError: Exception? = null
        val stopped = mutableListOf<String>()
        val removed = mutableListOf<Pair<String, Boolean>>()
        var removeResult: RecordingRemoveResult = RecordingRemoveResult.BlockedActive
        var safCleared = 0
        val smbTested = mutableListOf<SmbDvrConfig>()
        var smbResult = SmbTestResult(ok = true, encrypted = true)
        var uriResolves = 0
        var localMedia = false
        var running = false
        var deleting = false
        override fun hasLocalMediaParts(recording: Recording) = localMedia
        override fun isRecordingServiceRunning(recordingId: String) = running
        override fun isRecordingDeleting(recordingId: String) = deleting

        override fun putDvrPadding(pre: Int, post: Int) { padding = pre to post }
        override fun putCommercialSkipMode(mode: CommercialSkipMode) { skipMode = mode }
        override fun putCommercialJumpSec(sec: Int) { jumpSec = sec }
        override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording {
            scheduleError?.let { throw it }
            scheduled += Triple(item, prePaddingMinutes, postPaddingMinutes)
            return item
        }
        override fun stopRecordingService(recordingId: String) { stopped += recordingId }
        override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult {
            removed += item.id to forceRemoveRowOnly
            return removeResult
        }
        override fun clearSafTreeUri() { safCleared++ }
        val savedTrees = mutableListOf<String>()
        override fun isSafTreeWritable(treeUri: String): Boolean = true
        override fun persistSafTreeUri(treeUri: String): Boolean { fail("unexpected"); return false }
        override fun saveSafTreeUri(treeUri: String) { savedTrees += treeUri }
        override fun describeConfiguredTree(): String? = null
        override fun resolvePlaybackUris(item: Recording): List<String> { uriResolves++; return emptyList() }
        override fun isChasePlayReady(item: Recording) = true
        override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult { smbTested += config; return smbResult }
    }

    private class FakeSecrets(var cfg: SmbDvrConfig = SmbDvrConfig()) : SmbDvrSecretStore {
        var cleared = 0
        override fun getSmbDvrConfig() = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cleared++; cfg = SmbDvrConfig() }
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = if (args.isEmpty()) "${key.name}" else "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: DvrController,
        val ui: FakeUi,
        val host: FakeHost,
        val platform: FakePlatform,
        val secrets: FakeSecrets,
        val toasts: ToastController,
    )

    private fun TestScope.env(initial: MainUiState = MainUiState(), secrets: FakeSecrets = FakeSecrets()): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ui = FakeUi(initial); val host = FakeHost(); val platform = FakePlatform()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = DvrController(
            parent = parent,
            ui = ui,
            host = host,
            platform = platform,
            secretStore = secrets,
            dbProvider = { error("Room must not be touched by these paths") },
            configMutex = Mutex(),
            toasts = toasts,
            strings = FakeStrings,
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { NOW_MS },
        )
        return Env(c, ui, host, platform, secrets, toasts)
    }

    private fun channel(id: String = "c1") =
        ChannelEntity(channelId = id, sourceId = "src", title = "Title $id", tvgIdLower = id, streamRef = "https://x/$id.ts")

    private fun recording(channelId: String = "c1") = Recording(
        id = "rec-$channelId",
        channelId = channelId,
        sourceId = "src",
        channelTitle = "Title $channelId",
        groupKey = "g",
        feedKey = "",
        title = "Show",
        startMs = NOW_MS,
        endMs = NOW_MS + 60_000L,
    )

    private val restricted = ParentRules(enabled = true, unlocked = false, channels = setOf("c1"))

    @Test
    fun trashIsLimitedToFinalLocalCaptures() = runTest(dispatcher) {
        val controller = env().c
        val saved = recording().copy(status = Recording.COMPLETE)
        assertTrue(controller.isTrashEligible(saved))
        assertTrue(controller.isTrashEligible(saved.copy(status = Recording.PARTIAL)))
        for (status in listOf(Recording.ACTIVE, Recording.SCHEDULED, Recording.DELETING, Recording.FAILED, Recording.SKIPPED)) {
            assertFalse(controller.isTrashEligible(saved.copy(status = status)))
        }
        assertFalse(controller.isTrashEligible(saved.copy(sourceId = Recording.NAS_SHARED_SOURCE_ID)))
        assertFalse(controller.isTrashEligible(saved.copy(smbRelativePath = "remote/file.ts")))
        assertFalse(controller.isTrashEligible(saved.copy(smbTargetId = "share")))
        assertFalse(controller.isTrashEligible(saved.copy(safDocumentUri = "content://fixture")))
        assertFalse(controller.isTrashEligible(saved.copy(originDevice = "Companion")))
    }

    @Test
    fun trashIsScopedReversibleAndIndependentOfTheRecordingAndScheduler() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("local-trash").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("recordings.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-trash-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val saved = recording().copy(status = Recording.COMPLETE)
        val initial = MainUiState(recordings = listOf(saved))
        val ui = FakeUi(initial)
        val owner = initial.activeProfile.id
        val prefs = InMemoryPreferencesStore()
        val platform = FakePlatform()
        val controller = DvrController(
            parent, ui, FakeHost(), platform, FakeSecrets(), { db }, Mutex(),
            ToastController(parent, mainImmediate = mainDisp), FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp,
        )
        suspend fun trash(hide: Boolean) = controller.setLocalTrashed(prefs, owner, saved, hide)
        suspend fun hidden() = withTimeout(10_000) { controller.observeLocalTrash(prefs, ui.value.activeProfile.id).first() }
        try {
            db.recordingDao().insert(saved)
            assertFalse(trash(true)) // No local media present.
            platform.localMedia = true
            platform.running = true
            assertFalse(trash(true))
            platform.running = false
            platform.deleting = true
            assertFalse(trash(true))
            platform.deleting = false
            assertTrue(trash(true))
            assertEquals(setOf(saved.id), hidden())
            assertEquals(saved, db.recordingDao().find(saved.id))
            ui.update { initial.copy(activeProfile = initial.activeProfile.copy(id = "another")) }
            assertTrue(hidden().isEmpty())
            assertFalse(trash(false))
            ui.update { initial.copy(parent = restricted) }
            assertFalse(trash(false))
            ui.update { initial }
            assertEquals(setOf(saved.id), hidden())
            assertTrue(trash(false))
            assertTrue(hidden().isEmpty())
            assertTrue(platform.scheduled.isEmpty() && platform.stopped.isEmpty() && platform.removed.isEmpty())
            assertEquals(saved, db.recordingDao().find(saved.id))
            assertTrue(trash(true))
            db.recordingDao().deleteIdle(saved.id)
            assertTrue(hidden().isEmpty())
            assertFalse(trash(false)) // Stale UI snapshot cannot resurrect a permanently removed row.
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun paddingAndCommercialPrefsAreClampedPersistedAndPublished() = runTest(dispatcher) {
        val e = env()
        e.c.setDvrPadding(99, 999)
        assertEquals(15 to 120, e.platform.padding)
        assertEquals(15, e.ui.value.dvrPrePaddingMin)
        assertEquals(120, e.ui.value.dvrPostPaddingMin)

        e.c.setCommercialSkipMode(CommercialSkipMode.AUTO_SKIP)
        assertEquals(CommercialSkipMode.AUTO_SKIP, e.platform.skipMode)
        assertEquals(CommercialSkipMode.AUTO_SKIP, e.ui.value.commercialSkipMode)

        e.c.setCommercialJumpSeconds(-5)
        val expected = CommercialSkipPolicy.clampJumpSec(-5)
        assertEquals(expected, e.platform.jumpSec)
        assertEquals(expected, e.ui.value.commercialJumpSec)
    }

    @Test
    fun latestTreeChoiceWinsEvenWhenAnEarlierCheckIsQueued() = runTest(dispatcher) {
        val e = env()
        e.c.setDvrSafTreeUri("content://folder/a")
        e.c.setDvrSafTreeUri(null)
        runCurrent()
        assertTrue(e.platform.savedTrees.isEmpty())
        assertNull(e.ui.value.dvrSafTreeUri)
        e.c.setDvrSafTreeUri("content://folder/a")
        e.c.setDvrSafTreeUri("content://folder/b")
        runCurrent()
        assertEquals(listOf("content://folder/b"), e.platform.savedTrees)
        assertEquals("content://folder/b", e.ui.value.dvrSafTreeUri)
    }

    @Test
    fun disablingModuleClearsBusyTestAndRejectsIncompleteEnabledLanSetup() = runTest(dispatcher) {
        val existing = SmbDvrConfig(enabled = true, host = "192.168.1.10", share = "Media", password = "saved")
        val e = env(MainUiState(smbDvr = SmbDvrUiState(host = existing.host, share = existing.share)), secrets = FakeSecrets(existing))
        e.c.testSmbDvrConnection()
        assertTrue(e.ui.value.smbDvr.testing)
        e.c.shutdownForModuleDisabled()
        assertFalse(e.ui.value.smbDvr.testing)
        for (submission in listOf(WebSmbSubmission(host = "", share = "Media"), WebSmbSubmission(host = existing.host, share = ""))) {
            try {
                e.c.configureSmbFromLan(submission)
                fail("An enabled NAS needs both fields")
            } catch (_: IllegalArgumentException) {
                assertEquals(existing, e.secrets.cfg)
            }
        }
    }

    @Test
    fun clearingSafTreeResetsStateAndToasts() = runTest(dispatcher) {
        val e = env(MainUiState(dvrSafTreeUri = "content://x", dvrSafFolderLabel = "X"))
        e.c.setDvrSafTreeUri(null)
        assertEquals(1, e.platform.safCleared)
        assertNull(e.ui.value.dvrSafTreeUri)
        assertNull(e.ui.value.dvrSafFolderLabel)
        runCurrent()
        assertEquals("${VmStringKey.ERR_DVR_STORAGE_RESET}", e.toasts.state.value?.message)
    }

    @Test
    fun nonContentSafUriIsRejected() = runTest(dispatcher) {
        val e = env()
        e.c.setDvrSafTreeUri("file:///sdcard")
        runCurrent()
        assertEquals("${VmStringKey.ERR_DVR_FOLDER_INVALID}", e.toasts.state.value?.message)
        assertEquals(0, e.platform.safCleared)
    }

    @Test
    fun addRecordingRefusedByParentalGateDoesNotSchedule() = runTest(dispatcher) {
        val e = env()
        e.host.allows = false
        val err = e.c.addRecording(channel(), "Show", NOW_MS + 60_000L, NOW_MS + 120_000L)
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL}", err)
        assertTrue(e.platform.scheduled.isEmpty())
    }

    @Test
    fun addRecordingSchedulesWithStatePaddingAndToasts() = runTest(dispatcher) {
        val e = env(MainUiState(dvrPrePaddingMin = 3, dvrPostPaddingMin = 7))
        val err = e.c.addRecording(channel(), "", NOW_MS + 60_000L, NOW_MS + 120_000L)
        assertNull(err)
        val (item, pre, post) = e.platform.scheduled.single()
        assertEquals(3, pre)
        assertEquals(7, post)
        assertEquals("Title c1", item.title) // blank title falls back to the channel title
        assertEquals("c1", item.channelId)
        runCurrent()
        assertEquals("${VmStringKey.ERR_RECORDING_SCHEDULED}", e.toasts.state.value?.message)
    }

    @Test
    fun addRecordingKeepsTheGuideRatingAndTreatsAFailedLookupAsAdult() = runTest(dispatcher) {
        val e = env()
        e.host.broadcastRating = { "TV-MA" }
        assertNull(e.c.addRecording(channel(), "Show", NOW_MS + 60_000L, NOW_MS + 120_000L))
        e.host.broadcastRating = { error("guide unavailable") }
        assertNull(e.c.addRecording(channel(), "Show", NOW_MS + 180_000L, NOW_MS + 240_000L))
        assertEquals(listOf("TV-MA", "ADULT"), e.platform.scheduled.map { it.first.contentRating })
    }

    @Test
    fun addRecordingReturnsSchedulerValidationMessage() = runTest(dispatcher) {
        val e = env()
        e.platform.scheduleError = IllegalStateException("overlap")
        assertEquals("overlap", e.c.addRecording(channel(), "Show", NOW_MS, NOW_MS + 1))
        e.platform.scheduleError = RuntimeException("io")
        assertEquals("${VmStringKey.ERR_RECORDING_SCHEDULE_FAILED}", e.c.addRecording(channel(), "Show", NOW_MS, NOW_MS + 1))
    }

    @Test
    fun addRecordingLocalizesTypedDesktopSchedulerFailures() = runTest(dispatcher) {
        // D-45: desktop scheduler messages are English log text; the user sees the localized key instead.
        val e = env()
        val cases = listOf(
            DvrScheduleRejectedException(DvrScheduleErrorReason.CONNECTION_OVERLAP, "English overlap") to
                "${VmStringKey.RECORDINGS_ERR_CONNECTION_OVERLAP}",
            DvrScheduleRejectedException(DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN, "English dup") to
                "${VmStringKey.RECORDINGS_ERR_DUPLICATE_TIME}",
            DvrScheduleRejectedException(DvrScheduleErrorReason.WINDOW_ENDED, "English ended") to
                "${VmStringKey.RECORDINGS_ERR_WINDOW_ENDED}",
            DvrScheduleRejectedException(DvrScheduleErrorReason.SOURCE_DISABLED, "English source") to
                "${VmStringKey.RECORDINGS_ERR_ENABLE_SOURCE}",
            DvrScheduleRejectedException(DvrScheduleErrorReason.DEVICE_LIMIT, "English limit", limit = 4) to
                "${VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT}:4",
            DvrScheduleUnavailableException(DvrScheduleErrorReason.OS_SCHEDULER_FAILED, "schtasks /Run failed") to
                "${VmStringKey.ERR_RECORDING_SCHEDULE_FAILED}",
        )
        for ((error, expected) in cases) {
            e.platform.scheduleError = error
            assertEquals(expected, e.c.addRecording(channel(), "Show", NOW_MS, NOW_MS + 1))
        }
    }

    @Test
    fun stopAndResolveAreGatedByRecordingAccess() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.c.stopRecording(recording("c1"))
        assertTrue(e.platform.stopped.isEmpty())
        assertTrue(e.c.resolveRecordingPlaybackUris(recording("c1")).isEmpty())
        assertEquals(0, e.platform.uriResolves)
        assertFalse(e.c.canChasePlayRecording(recording("c1")))

        e.ui.update { it.copy(parent = ParentRules()) }
        e.c.stopRecording(recording("c1"))
        assertEquals(listOf("rec-c1"), e.platform.stopped)
        e.c.resolveRecordingPlaybackUris(recording("c1"))
        assertEquals(1, e.platform.uriResolves)
        assertTrue(e.c.canChasePlayRecording(recording("c1")))
    }

    @Test
    fun removeRecordingMapsResultsToToastOrForceRemovePrompt() = runTest(dispatcher) {
        val e = env()
        e.platform.removeResult = RecordingRemoveResult.BlockedActive
        e.c.removeRecording(recording())
        runCurrent()
        assertEquals("${VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE}", e.toasts.state.value?.message)
        assertNull(e.ui.value.pendingForceRemoveRecording)

        e.platform.removeResult = RecordingRemoveResult.NasTargetMismatch
        e.c.removeRecording(recording())
        runCurrent()
        assertEquals(
            PendingForceRemoveRecording(recording = recording(), storageLabel = "SMB", nasTargetMismatch = true),
            e.ui.value.pendingForceRemoveRecording,
        )

        e.platform.removeResult = RecordingRemoveResult.StorageDeleteFailed("SAF", "denied")
        e.c.removeRecording(recording())
        runCurrent()
        assertEquals(
            PendingForceRemoveRecording(recording = recording(), storageLabel = "SAF", nasTargetMismatch = false),
            e.ui.value.pendingForceRemoveRecording,
        )
        assertEquals(listOf(false, false, false), e.platform.removed.map { it.second })
    }

    @Test
    fun removeRecordingDeniedByParentalGateDoesNothing() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.c.removeRecording(recording("c1"))
        runCurrent()
        assertTrue(e.platform.removed.isEmpty())
    }

    @Test
    fun confirmForceRemoveClearsPromptAndForcesRowRemoval() = runTest(dispatcher) {
        val pending = PendingForceRemoveRecording(recording = recording(), storageLabel = "SMB", nasTargetMismatch = true)
        val e = env(MainUiState(pendingForceRemoveRecording = pending))
        e.platform.removeResult = RecordingRemoveResult.BlockedActive
        e.c.confirmForceRemoveRecordingFromList()
        assertNull(e.ui.value.pendingForceRemoveRecording) // cleared synchronously
        runCurrent()
        assertEquals(listOf("rec-c1" to true), e.platform.removed)
        assertEquals("${VmStringKey.RECORDINGS_DELETE_BLOCKED_ACTIVE}", e.toasts.state.value?.message)

        e.c.confirmForceRemoveRecordingFromList() // nothing pending: no-op
        runCurrent()
        assertEquals(1, e.platform.removed.size)
    }

    @Test
    fun dismissForceRemoveClearsPrompt() = runTest(dispatcher) {
        val pending = PendingForceRemoveRecording(recording = recording(), storageLabel = "SMB", nasTargetMismatch = false)
        val e = env(MainUiState(pendingForceRemoveRecording = pending))
        e.c.dismissForceRemoveRecording()
        assertNull(e.ui.value.pendingForceRemoveRecording)
    }

    @Test
    fun restrictedModeRedirectsEveryDvrConfigWriteToSettings() = runTest(dispatcher) {
        val e = env(MainUiState(parent = ParentRules(enabled = true, unlocked = false)))
        e.c.addAutoDvrRule("L", AutoDvrRuleTypes.KEYWORD, "news")
        e.c.updateAutoDvrRule("id", "L2", AutoDvrRuleTypes.KEYWORD, "news2")
        e.c.addMyTeamsAutoDvrRules()
        e.c.toggleAutoDvrRule("id", true)
        e.c.deleteAutoDvrRule("id")
        e.c.saveSmbDvrConfig(true, "192.168.1.10", "Media", "", "u", "p", false)
        e.c.testSmbDvrConnection()
        e.c.clearSmbDvrConfig()
        runCurrent()
        assertEquals(8, e.host.settingsOpened)
        assertTrue(e.platform.smbTested.isEmpty())
        assertEquals(0, e.secrets.cleared)
        assertFalse(e.ui.value.smbDvr.testing)
    }

    @Test
    fun addAutoDvrRuleValidationAndClientSideCap() = runTest(dispatcher) {
        val full = List(ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            AutoDvrRuleEntity(id = "r$it", label = "r", ruleType = AutoDvrRuleTypes.KEYWORD, matchQuery = "q", createdAtEpochMs = 0L)
        }
        val e = env(MainUiState(autoDvrRules = full))
        e.c.addAutoDvrRule("L", AutoDvrRuleTypes.KEYWORD, "   ") // blank query: ignored
        e.c.addAutoDvrRule("L", AutoDvrRuleTypes.CHANNEL_SHOW, "show", channelId = " ") // channel rule without channel
        runCurrent()
        assertNull(e.toasts.state.value)
        e.c.addAutoDvrRule("L", AutoDvrRuleTypes.KEYWORD, "news")
        runCurrent() // the cap check runs before any Room access
        assertEquals(
            "${VmStringKey.ERR_LIMIT_AUTODVR_RULES}:${ConfigBackupCodec.MAX_AUTO_DVR_RULES}",
            e.toasts.state.value?.message,
        )
    }

    @Test
    fun saveSmbRejectsNonLanHostAndInvalidPaths() = runTest(dispatcher) {
        val e = env()
        e.c.saveSmbDvrConfig(true, "8.8.8.8", "Media", "", "u", "p", false)
        runCurrent()
        assertEquals("${VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN}", e.ui.value.smbDvr.testResultMessage)
        assertEquals(false, e.ui.value.smbDvr.testResultOk)

        e.c.saveSmbDvrConfig(true, "192.168.1.10", "a/b", "", "u", "p", false)
        runCurrent()
        assertEquals("${VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SHARE}", e.ui.value.smbDvr.testResultMessage)

        e.c.saveSmbDvrConfig(true, "192.168.1.10", "Media", "../up", "u", "p", false)
        runCurrent()
        assertEquals("${VmStringKey.SETTINGS_DVR_SMB_ERR_INVALID_SUBDIR}", e.ui.value.smbDvr.testResultMessage)
        assertEquals(SmbDvrConfig(), e.secrets.cfg)
        assertEquals(0, e.host.secretsRefreshed)
    }

    @Test
    fun passwordReplacementPublishesANewSaveEvenWhenTheVisibleFieldsAreIdentical() = runTest(dispatcher) {
        val e = env()
        fun save(password: String) {
            e.c.saveSmbDvrConfig(true, "192.168.1.10", "Media", "", "u", password, false)
        }
        save("before")
        runCurrent()
        val original = e.ui.value.smbDvr
        save("after")
        runCurrent()
        assertEquals("after", e.secrets.cfg.password)
        assertEquals(original.copy(saveRevision = original.saveRevision + 1), e.ui.value.smbDvr)
    }

    @Test
    fun saveSmbKeepsExistingPasswordForSameEndpoint() = runTest(dispatcher) {
        val existing = SmbDvrConfig(enabled = true, host = "192.168.1.10", share = "Media", username = "u", password = "secret")
        val e = env(secrets = FakeSecrets(existing))
        e.c.saveSmbDvrConfig(true, " 192.168.1.10 ", "Media", "", "u", "", keepExistingPassword = true)
        runCurrent()
        val saved = e.secrets.cfg
        assertEquals("secret", saved.password)
        assertEquals("Dialbird", saved.subdir) // empty subdir defaults
        assertTrue(saved.enabled)
        assertEquals(1, e.host.secretsRefreshed)
        assertEquals(e.c.smbConfigToUiState(saved), e.ui.value.smbDvr)
        assertTrue(e.ui.value.smbDvr.hasPassword)
    }

    @Test
    fun testSmbConnectionPublishesTestingThenLocalizedResult() = runTest(dispatcher) {
        val e = env(MainUiState(smbDvr = SmbDvrUiState(host = "192.168.1.10", share = "Media", subdir = "Rec")))
        e.platform.smbResult = SmbTestResult(ok = true, encrypted = true)
        e.c.testSmbDvrConnection()
        assertTrue(e.ui.value.smbDvr.testing) // set synchronously before the IO job
        runCurrent()
        assertFalse(e.ui.value.smbDvr.testing)
        assertEquals(true, e.ui.value.smbDvr.testResultOk)
        assertEquals("${VmStringKey.SMB_CONNECTED_ENCRYPTED}:/Media/Rec", e.ui.value.smbDvr.testResultMessage)

        e.platform.smbResult = SmbTestResult(ok = false, errorCode = "AUTH_FAILED")
        e.c.testSmbDvrConnection()
        runCurrent()
        assertEquals(false, e.ui.value.smbDvr.testResultOk)
        assertEquals("${VmStringKey.SMB_ERR_AUTH_FAILED}", e.ui.value.smbDvr.testResultMessage)
    }

    @Test
    fun clearSmbCancelsPendingTestAndResetsState() = runTest(dispatcher) {
        val e = env(MainUiState(smbDvr = SmbDvrUiState(enabled = true, host = "192.168.1.10", share = "Media")))
        e.c.testSmbDvrConnection()
        e.c.clearSmbDvrConfig()
        runCurrent()
        assertTrue("the queued test must be cancelled", e.platform.smbTested.isEmpty())
        assertEquals(1, e.secrets.cleared)
        assertEquals(1, e.host.secretsRefreshed)
        assertEquals(SmbDvrUiState(), e.ui.value.smbDvr)
    }

    @Test
    fun localizeSmbErrorCodes() = runTest(dispatcher) {
        val e = env()
        assertEquals(VmStringKey.SMB_ERR_TIMEOUT, e.c.localizeSmbErrorKey("TIMEOUT"))
        assertEquals(VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN, e.c.localizeSmbErrorKey("NON_LAN_HOST"))
        assertEquals(VmStringKey.SMB_ERR_GENERIC, e.c.localizeSmbErrorKey(null))
        assertEquals(VmStringKey.SMB_ERR_GENERIC, e.c.localizeSmbErrorKey("WHATEVER"))
    }

    @Test
    fun configureSmbFromLanValidatesAndSaves() = runTest(dispatcher) {
        val e = env()
        try {
            e.c.configureSmbFromLan(WebSmbSubmission(host = "8.8.8.8", share = "Media"))
            fail("non-LAN host must be rejected")
        } catch (ex: IllegalArgumentException) {
            assertEquals("${VmStringKey.SETTINGS_DVR_SMB_ERR_NON_LAN}", ex.message)
        }

        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false)) }
        try {
            e.c.configureSmbFromLan(WebSmbSubmission(host = "192.168.1.10", share = "Media"))
            fail("restricted mode must be rejected")
        } catch (ex: IllegalStateException) {
            assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED}", ex.message)
        }

        e.ui.update { it.copy(parent = ParentRules()) }
        val msg = e.c.configureSmbFromLan(
            WebSmbSubmission(host = "192.168.1.10", share = "Media", subdir = "", username = " u ", password = "pw"),
        )
        assertEquals("${VmStringKey.SETTINGS_SMB_SAVED_TOAST}", msg)
        assertEquals("Dialbird", e.secrets.cfg.subdir)
        assertEquals("u", e.secrets.cfg.username)
        assertEquals("pw", e.secrets.cfg.password)
        assertEquals(e.c.smbConfigToUiState(e.secrets.cfg), e.ui.value.smbDvr)
    }

    @Test
    fun nasSyncWithoutSmbConfigToastsUnlessSilent() = runTest(dispatcher) {
        val e = env()
        e.c.syncSharedNasDvrLibrary(silent = true)
        runCurrent()
        assertNull(e.toasts.state.value)
        assertFalse(e.ui.value.isSyncingNasLibrary)

        e.c.syncSharedNasDvrLibrary()
        runCurrent()
        assertEquals("${VmStringKey.RECORDINGS_NAS_SYNC_NOT_CONFIGURED}", e.toasts.state.value?.message)
        assertFalse(e.ui.value.isSyncingNasLibrary)
    }

    // ---- Recording scheduling decisions ----

    @Test
    fun addRecordingForAProgrammeAlreadyOnAirStartsImmediately() = runTest(dispatcher) {
        val e = env()
        assertNull(e.c.addRecording(channel(), "Live now", NOW_MS - 60_000L, NOW_MS + 60_000L))
        runCurrent()
        assertEquals("${VmStringKey.ERR_RECORDING_STARTED}", e.toasts.state.value?.message)

        // Starting exactly now also counts as already started (only a future start is "scheduled").
        assertNull(e.c.addRecording(channel(), "Edge", NOW_MS, NOW_MS + 60_000L))
        runCurrent()
        assertEquals("${VmStringKey.ERR_RECORDING_STARTED}", e.toasts.state.value?.message)
        assertEquals(2, e.platform.scheduled.size)
    }

    @Test
    fun addRecordingTargetsTheAuthoritativeChannelWithItsCustomGroupAndExplicitPadding() = runTest(dispatcher) {
        val display = channel("c1").copy(title = "Display Title", bucket = "display-bucket")
        val raw = ChannelEntity(
            channelId = "raw1", sourceId = "src-raw", title = "Raw Title", tvgIdLower = "raw1",
            streamRef = "https://x/raw1.ts", bucket = "raw-bucket", canonicalKey = "feed-raw1",
        )
        val e = env(
            MainUiState(
                dvrPrePaddingMin = 3,
                dvrPostPaddingMin = 7,
                channelPrefs = mapOf("raw1" to ChannelPrefEntity(channelId = "raw1", customGroup = "  Kids  ")),
            ),
        )
        e.host.raw["c1"] = raw
        assertNull(e.c.addRecording(display, "Show", NOW_MS + 60_000L, NOW_MS + 120_000L, prePaddingMin = 1, postPaddingMin = 2))
        val (item, pre, post) = e.platform.scheduled.single()
        assertEquals("explicit padding wins over the settings default", 1 to 2, pre to post)
        assertEquals("raw1", item.channelId)
        assertEquals("src-raw", item.sourceId)
        assertEquals("feed-raw1", item.feedKey)
        assertEquals("the user-facing title comes from the displayed channel", "Display Title", item.channelTitle)
        assertEquals("a trimmed custom group overrides the raw bucket", "Kids", item.groupKey)
        assertEquals(NOW_MS + 60_000L, item.startMs)
        assertEquals(NOW_MS + 120_000L, item.endMs)
    }

    @Test
    fun addRecordingFallsBackToTheRawBucketWithoutACustomGroup() = runTest(dispatcher) {
        val e = env(MainUiState(channelPrefs = mapOf("c1" to ChannelPrefEntity(channelId = "c1", customGroup = "   "))))
        e.c.addRecording(channel().copy(bucket = "News"), "Show", NOW_MS + 1, NOW_MS + 2)
        assertEquals("News", e.platform.scheduled.single().first.groupKey)
    }

    @Test
    fun addRecordingIsRefusedWhenEitherTheDisplayedOrTheRawChannelIsBlocked() = runTest(dispatcher) {
        val e = env()
        e.host.raw["c1"] = channel("raw1")
        e.host.blockedIds = setOf("raw1")
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL}", e.c.addRecording(channel("c1"), "Show", NOW_MS + 1, NOW_MS + 2))
        e.host.blockedIds = setOf("c1")
        assertEquals("${VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL}", e.c.addRecording(channel("c1"), "Show", NOW_MS + 1, NOW_MS + 2))
        assertTrue(e.platform.scheduled.isEmpty())
        e.host.blockedIds = emptySet()
        assertNull(e.c.addRecording(channel("c1"), "Show", NOW_MS + 1, NOW_MS + 2))
        assertEquals("raw1", e.platform.scheduled.single().first.channelId)
    }

    // ---- Parental lock / unlock transitions ----

    @Test
    fun lockingWhileAForceRemovePromptIsOpenMakesConfirmANoOpUntilUnlocked() = runTest(dispatcher) {
        val pending = PendingForceRemoveRecording(recording = recording("c1"), storageLabel = "SMB", nasTargetMismatch = true)
        val e = env(MainUiState(pendingForceRemoveRecording = pending))
        e.ui.update { it.copy(parent = restricted) }
        e.c.confirmForceRemoveRecordingFromList()
        runCurrent()
        assertNull("the prompt is still dismissed", e.ui.value.pendingForceRemoveRecording)
        assertTrue("but nothing is removed for a locked channel", e.platform.removed.isEmpty())

        // After the PIN unlock the same recording can be removed again.
        e.ui.update { it.copy(parent = restricted.copy(unlocked = true)) }
        e.platform.removeResult = RecordingRemoveResult.BlockedActive
        e.c.removeRecording(recording("c1"))
        runCurrent()
        assertEquals(listOf("rec-c1" to false), e.platform.removed)
    }

    @Test
    fun lockingBlocksAllMutationsAndGatesPlaybackOnLockedChannels() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.host.raw["c1"] = channel("c1")
        e.host.raw["c2"] = channel("c2")
        e.c.stopRecording(recording("c2"))
        assertTrue("locked mode blocks Stop on visible channels", e.platform.stopped.isEmpty())
        e.c.stopRecording(recording("c1"))
        assertTrue(e.platform.stopped.isEmpty())
        assertTrue(e.c.canAccessRecording(recording("c2")))
        assertFalse(e.c.canAccessRecording(recording("c1")))
        e.ui.update { it.copy(parent = restricted.copy(unlocked = true)) }
        assertTrue(e.c.canAccessRecording(recording("c1")))
    }

    @Test
    fun orphanedLocalRecordingUsesTheSameProfileRulesAsTheLibrary() = runTest(dispatcher) {
        val e = env()
        val orphan = recording("missing")
        assertTrue(e.c.canAccessRecording(orphan))
        e.ui.update { it.copy(activeProfile = it.activeProfile.copy(allowedGroupsJson = """["g"]""")) }
        assertFalse(e.c.canAccessRecording(orphan))
        assertTrue(e.c.canAccessRecording(orphan.copy(sourceId = Recording.NAS_SHARED_SOURCE_ID)))
    }

    @Test
    fun dispatcharrBookmarkScopeClampingAndCompletion() {
        val secrets = SourceSecrets(dispatcharrUrl = "https://provider.invalid", dispatcharrApiToken = "private-token")
        val rec = DispatcharrServerRecording(id = 1_000_000_000_007L, channelId = 2, sourceId = "first")
        val scope = DispatcharrProgress.scope(rec.sourceId, secrets)
        val id = DispatcharrProgress.id(scope, rec)
        assertTrue(rec.id.toString() in id)
        assertFalse("provider.invalid" in id || "private-token" in id)
        assertFalse(scope == DispatcharrProgress.scope("second", secrets))
        val tokenOnly = secrets.copy(dispatcharrApiUsername = "stale")
        assertFalse(DispatcharrProgress.scope("first", tokenOnly) ==
            DispatcharrProgress.scope("first", tokenOnly.copy(dispatcharrApiToken = "other")))
        val login = tokenOnly.copy(dispatcharrApiPassword = "fixture")
        assertEquals(DispatcharrProgress.scope("first", login),
            DispatcharrProgress.scope("first", login.copy(dispatcharrApiToken = "refreshed")))
        assertFalse(scope == DispatcharrProgress.scope("first", secrets.copy(dispatcharrUrl = "https://replacement.invalid")))
        assertFalse(id == DispatcharrProgress.id(scope, rec.copy(id = 7)))
        assertFalse(id == DispatcharrProgress.id(scope, rec.copy(startEpochSec = 1)))
        assertEquals(id, DispatcharrProgress.id(scope, rec.copy(fileUrl = "https://provider.invalid/new")))
        val row = DispatcharrProgress.row(id, "owner", 90_000, 60_000, NOW_MS)
        assertEquals(59_000L, row.positionMs)
        assertEquals(54_000L, DispatcharrProgress.resume(row, "owner", id, 5))
        assertEquals(0L, DispatcharrProgress.resume(row, "other", id, 0))
        assertEquals(0L, DispatcharrProgress.resume(row, "owner", "another-id", 0))
        assertEquals(0L, DispatcharrProgress.bounded(4_999, 10_000))
        val live = rec.copy(status = DispatcharrRecordingStatus.RECORDING, startEpochSec = 10)
        assertEquals(30_000L, DispatcharrProgress.available(live, 600_000, 40_000))
        assertEquals(24_000L, DispatcharrProgress.available(live, 24_000, 40_000))
        assertEquals(30_000L, DispatcharrProgress.available(live, 0, 40_000))
        assertFalse(DispatcharrProgress.finished(DispatcharrRecordingStatus.RECORDING, true, 60_000, 60_000))
        assertFalse(DispatcharrProgress.finished(DispatcharrRecordingStatus.STOPPED, true, 60_000, 60_000))
        assertFalse(DispatcharrProgress.finished(DispatcharrRecordingStatus.COMPLETED, true, 35_000, 60_000))
        assertFalse(DispatcharrProgress.finished(DispatcharrRecordingStatus.COMPLETED, false, 60_000, 60_000))
        assertTrue(DispatcharrProgress.finished(DispatcharrRecordingStatus.COMPLETED, true, 60_000, 60_000))
    }

    @Test
    fun dispatcharrResumeReopensRoomAndReauthorizesBeforeUsingRotatedUrl() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("dispatcharr-progress").toFile()
        val file = dir.resolve("bookmarks.db")
        var db = DialbirdDatabase.buildJvmDatabase(file)
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-resume-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val source = PlaylistSourceEntity(
            id = "disp", name = "Dispatcharr", sourceType = SourceType.DISPATCHARR.name,
            classificationMode = "CURATED_PASSTHROUGH", enabled = true,
        )
        val ui = FakeUi(MainUiState(sources = listOf(source), rewindOnResumeSec = 0))
        val profile = ui.value.activeProfile.id
        val secrets = InMemorySecretStore().apply {
            setSecrets("disp", SourceSecrets(dispatcharrUrl = "https://server.invalid", dispatcharrApiToken = "fixture"))
        }
        val revoked = java.util.concurrent.atomic.AtomicBoolean(false)
        val details = java.util.concurrent.atomic.AtomicInteger()
        fun recording(path: String) = """{"id":17,"channel":5,"title":"News","status":"completed",
            "start_time":"2026-01-01T00:00:00Z","file_url":"https://server.invalid/$path.ts"}"""
        val http = trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api/accounts/users/me/" -> if (revoked.get()) """{"user_level":0}""" else """{"user_level":10}"""
                "/api/channels/recordings/" -> "[${recording("initial")}]"
                "/api/channels/recordings/17/" -> recording("fresh-${details.incrementAndGet()}")
                else -> throw java.io.IOException("Unexpected request")
            }
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody(null)).build()
        }.build())
        val controller = DvrController(
            parent, ui, FakeHost(), FakePlatform(), FakeSecrets(), { db }, Mutex(),
            ToastController(parent, mainImmediate = mainDisp), FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp,
            sourceSecretProvider = secrets, dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(http)),
        )
        try {
            controller.refreshDispatcharrDvr()
            withTimeout(10_000) { while (ui.value.dispatcharrRecordings.isEmpty()) delay(10) }
            val rec = ui.value.dispatcharrRecordings.single()
            val first = checkNotNull(controller.openDispatcharrPlayback(rec, profile, restart = false))
            assertEquals(first.progressId, controller.visibleDispatcharrProgressId(rec, profile))
            assertNull(controller.visibleDispatcharrProgressId(rec, "other"))
            assertEquals("https://server.invalid/fresh-1.ts", first.media.first)
            controller.saveDispatcharrProgress(first, 28_000, 90_000, ended = false)
            val key = "dispatcharr_dvr:${first.progressId}"
            withTimeout(10_000) { while (db.playbackProgressDao().getByKey(key, profile) == null) delay(10) }
            assertTrue(db.playbackProgressDao().getAllAcrossProfiles().isEmpty())
            assertTrue(db.playbackProgressDao().getAll(profile).isEmpty())
            val sync = UserSyncRepository(db, InMemoryPreferencesStore(), secrets)
            sync.recordProgressDeleted(profile, key)
            sync.recordProgressDeleted(profile, "vod:ordinary")
            assertEquals(listOf("vod:ordinary"), sync.exportLocalPayload("fixture").watchProgress.map { it.itemKey })
            val secondSource = DispatcharrProgress.id(DispatcharrProgress.scope("other", secrets.getSecrets("disp")), rec)
            db.playbackProgressDao().upsert(DispatcharrProgress.row(secondSource, profile, 8_000, 60_000, NOW_MS))
            db.playbackProgressDao().upsert(DispatcharrProgress.row(first.progressId, "other", 9_000, 60_000, NOW_MS))
            db.close()
            db = DialbirdDatabase.buildJvmDatabase(file)
            val resumed = checkNotNull(controller.openDispatcharrPlayback(rec, profile, restart = false))
            assertEquals("https://server.invalid/fresh-2.ts", resumed.media.first)
            assertEquals(28_000L, resumed.startMs)
            assertFalse(controller.isDispatcharrPlaybackCurrent(first))
            controller.saveDispatcharrProgress(first, 0L, 0L, ended = false, restart = true)
            assertEquals(28_000L, db.playbackProgressDao().getByKey(key, profile)?.positionMs)
            controller.saveDispatcharrProgress(resumed, 0L, 0L, ended = false, restart = true)
            withTimeout(10_000) { while (db.playbackProgressDao().getByKey(key, profile) != null) delay(10) }
            controller.saveDispatcharrProgress(resumed, 2_000L, 90_000L, ended = false)
            controller.saveDispatcharrProgress(resumed, 28_000L, 90_000L, ended = false)
            withTimeout(10_000) { while (db.playbackProgressDao().getByKey(key, profile) == null) delay(10) }
            assertNull(controller.openDispatcharrPlayback(rec, "other", restart = false))
            revoked.set(true)
            assertNull(controller.openDispatcharrPlayback(rec, profile, restart = false))
            assertEquals(2, details.get())
            revoked.set(false)
            val restart = checkNotNull(controller.openDispatcharrPlayback(rec, profile, restart = true))
            assertEquals(0L, restart.startMs)
            assertEquals(28_000L, db.playbackProgressDao().getByKey(key, profile)?.positionMs)
            controller.saveDispatcharrProgress(restart, 90_000, 90_000, ended = true)
            withTimeout(10_000) { while (db.playbackProgressDao().getByKey(key, profile) != null) delay(10) }
            assertEquals(9_000L, db.playbackProgressDao().getByKey(key, "other")?.positionMs)
            controller.deleteDispatcharrRecording(rec)
            withTimeout(10_000) { while (db.playbackProgressDao().getByKey(key, "other") != null) delay(10) }
            assertEquals(8_000L, db.playbackProgressDao().getByKey("dispatcharr_dvr:$secondSource", profile)?.positionMs)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun dispatcharrDvrEnforcesParentalControlsAcrossRefreshStopDeleteAndPlayback() = runBlocking {
        val secretsProvider = InMemorySecretStore().apply {
            setSecrets(
                "disp-1",
                SourceSecrets(
                    dispatcharrUrl = "https://example.invalid",
                    dispatcharrApiToken = "tok-demo",
                ),
            )
        }
        val rotateBeforeList = java.util.concurrent.atomic.AtomicBoolean(false)
        val requestedPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val mockOkHttp = trackOkClient(
            okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    requestedPaths += "${req.method} $path"
                    if (path.endsWith("/api/accounts/users/me/") && rotateBeforeList.getAndSet(false)) {
                        secretsProvider.setSecrets(
                            "disp-1",
                            secretsProvider.getSecrets("disp-1").copy(dispatcharrUrl = "https://replacement.invalid"),
                        )
                    }
                    val jsonBody = when {
                        path.endsWith("/api/accounts/users/me/") ->
                            """{"id":1,"username":"demo","is_superuser":true,"user_level":10}"""
                        path.endsWith("/api/channels/recordings/") && req.method == "GET" ->
                            """[
                              {"id":10,"channel":1,"channel_name":"Blocked Sports","title":"Adult Show","start_time":1700000000,"end_time":1700003600,"status":"COMPLETED","file_url":"https://example.invalid/rec/10.ts"},
                              {"id":11,"channel":2,"channel_name":"Allowed News","title":"Evening News","start_time":1700000100,"end_time":1700003700,"status":"COMPLETED","file_url":"https://example.invalid/rec/11.ts"}
                            ]"""
                        else -> "{}"
                    }
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(jsonBody.toResponseBody(null))
                        .build()
                }
                .build(),
        )

        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-parental-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: DvrController? = null
        try {
            val blockedCh = channel("c-blocked").copy(sourceId = "disp-1", title = "Blocked Sports", bucket = "Adult")
            val allowedCh = channel("c-allowed").copy(sourceId = "disp-1", title = "Allowed News", bucket = "News")
            val ui = FakeUi(
                MainUiState(
                    parent = ParentRules(enabled = true, unlocked = false, groups = setOf("Adult")),
                    sources = listOf(
                        PlaylistSourceEntity(
                            id = "disp-1",
                            name = "Dispatcharr",
                            sourceType = SourceType.DISPATCHARR.name,
                            classificationMode = "CURATED_PASSTHROUGH",
                            enabled = true,
                        ),
                    ),
                ),
            )
            val host = FakeHost().apply {
                raw[blockedCh.channelId] = blockedCh
                raw[allowedCh.channelId] = allowedCh
            }
            val restrictedHost = object : DvrHost by host {
                override fun allowsChannelWithPrefs(
                    channel: ChannelEntity,
                    rules: ParentRules,
                    channelPrefs: Map<String, ChannelPrefEntity>,
                    profile: UserProfileEntity,
                ): Boolean = com.dialbird.app.data.config.ParentalGate.allowsChannel(channel, rules, channelPrefs[channel.channelId]?.customGroup)
            }
            val c = DvrController(
                parent = parent,
                ui = ui,
                host = restrictedHost,
                platform = FakePlatform(),
                secretStore = FakeSecrets(),
                dbProvider = { error("no Room needed") },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { NOW_MS },
                sourceSecretProvider = secretsProvider,
                dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(mockOkHttp)),
            )
            controller = c

            c.refreshDispatcharrDvr(silent = true)
            withTimeout(10_000) {
                while (requestedPaths.size < 2 || ui.value.isSyncingDispatcharrDvr) {
                    delay(10L)
                }
            }
            assertEquals(listOf(11L), ui.value.dispatcharrRecordings.map { it.id })

            val blockedRec = DispatcharrServerRecording(
                id = 10L,
                channelId = 1,
                channelName = "Blocked Sports",
                title = "Adult Show",
                status = DispatcharrRecordingStatus.COMPLETED,
                fileUrl = "https://example.invalid/rec/10.ts",
                sourceId = "disp-1",
            )
            val allowedRec = DispatcharrServerRecording(
                id = 11L,
                channelId = 2,
                channelName = "Allowed News",
                title = "Evening News",
                status = DispatcharrRecordingStatus.COMPLETED,
                fileUrl = "https://example.invalid/rec/11.ts",
                sourceId = "disp-1",
            )
            assertFalse(c.canAccessDispatcharrRecording(allowedRec.copy(sourceId = "another-provider")))
            assertNull(c.resolveDispatcharrRecordingPlayback(blockedRec))
            assertEquals("https://example.invalid/rec/11.ts", c.resolveDispatcharrRecordingPlayback(allowedRec)?.first)
            ui.update { it.copy(parent = it.parent.copy(lockReplays = true)) }
            assertNull(c.resolveDispatcharrRecordingPlayback(allowedRec))

            requestedPaths.clear()
            c.stopDispatcharrRecording(allowedRec)
            c.deleteDispatcharrRecording(allowedRec)
            withContext(mainDisp) { kotlinx.coroutines.yield() }
            assertTrue("stop/delete must be blocked while parent.restricted is true", requestedPaths.isEmpty())
            assertEquals(2, host.settingsOpened)

            rotateBeforeList.set(true)
            c.refreshDispatcharrDvr(silent = true)
            withTimeout(10_000) {
                while (rotateBeforeList.get() || ui.value.isSyncingDispatcharrDvr) delay(10L)
            }
            assertTrue(requestedPaths.none { it.endsWith("/api/channels/recordings/") })
            assertTrue(ui.value.dispatcharrRecordings.isEmpty())
            assertTrue(ui.value.dispatcharrDvrPrivilegesBySource.isEmpty())
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { controller?.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun stoppingARecordingNeverReachesAServerThatDidNotListIt() = runBlocking {
        val serverA = SourceSecrets(
            dispatcharrUrl = "https://a.example.com", dispatcharrApiUsername = "demo",
            dispatcharrApiPassword = "pw", dispatcharrApiToken = "tok-1",
        )
        val secretsProvider = InMemorySecretStore().apply { setSecrets("disp-1", serverA) }
        val stops = java.util.concurrent.CopyOnWriteArrayList<String>()
        val lists = java.util.concurrent.atomic.AtomicInteger()
        val refusedByB = java.util.concurrent.atomic.AtomicInteger()
        val http = trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            if (req.method == "POST" && path.endsWith("/stop/")) {
                stops += "${req.url.host}$path"
            } else if (req.url.host == "b.example.com") {
                refusedByB.incrementAndGet()
                throw java.io.IOException("unreachable")
            }
            val body = when {
                path.endsWith("/api/accounts/users/me/") ->
                    """{"id":1,"username":"demo","is_superuser":true,"user_level":10}"""
                path.endsWith("/api/channels/recordings/") -> {
                    lists.incrementAndGet()
                    """[{"id":12,"channel":2,"channel_name":"News","title":"Evening News","start_time":1700000100,"end_time":1700003700,"status":"recording"}]"""
                }
                else -> "{}"
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody(null)).build()
        }.build())
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-stop-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val ui = FakeUi(
            MainUiState(
                sources = listOf(
                    PlaylistSourceEntity(
                        id = "disp-1", name = "Dispatcharr", sourceType = SourceType.DISPATCHARR.name,
                        classificationMode = "CURATED_PASSTHROUGH", enabled = true,
                    ),
                ),
            ),
        )
        val toasts = ToastController(parent, mainImmediate = mainDisp)
        val c = DvrController(
            parent = parent, ui = ui, host = FakeHost(), platform = FakePlatform(), secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") }, configMutex = Mutex(), toasts = toasts, strings = FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp, nowMs = { NOW_MS },
            sourceSecretProvider = secretsProvider, dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(http)),
        )
        suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }
        // A successful stop refreshes the list, so each step waits for that before the next one.
        suspend fun listedTimes(count: Int) = until { lists.get() == count && !ui.value.isSyncingDispatcharrDvr }
        try {
            c.refreshDispatcharrDvr(silent = true)
            listedTimes(1)
            val rec = ui.value.dispatcharrRecordings.single()
            assertTrue(rec.accountScope.isNotBlank())
            c.stopDispatcharrRecording(rec.copy(accountScope = "previous-account"))
            until { toasts.state.value?.message == VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED.name || stops.isNotEmpty() }
            assertTrue("a stale row with the same source and recording IDs must be rejected", stops.isEmpty())
            toasts.dismissToast()
            c.stopDispatcharrRecording(rec)
            listedTimes(2)
            assertEquals(1, stops.size)

            // A renewed JWT for the same login is still the same server account.
            secretsProvider.setSecrets("disp-1", serverA.copy(dispatcharrApiToken = "tok-2"))
            c.invalidateDispatcharrCredentialCache("disp-1")
            assertEquals(1, ui.value.dispatcharrRecordings.size)
            c.stopDispatcharrRecording(rec)
            listedTimes(3)
            assertEquals(2, stops.size)
            assertTrue(stops.all { it.startsWith("a.example.com/") })

            secretsProvider.setSecrets("disp-1", serverA.copy(dispatcharrUrl = "https://b.example.com"))
            c.stopDispatcharrRecording(rec)
            until { toasts.state.value?.message == VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED.name || stops.size > 2 }
            assertEquals("another server's recording 12 was stopped", 2, stops.size)

            c.invalidateDispatcharrCredentialCache("disp-1")
            assertTrue(ui.value.dispatcharrRecordings.isEmpty())
            c.refreshDispatcharrDvr(silent = true)
            until { refusedByB.get() > 0 && !ui.value.isSyncingDispatcharrDvr }
            assertTrue("an unreachable new server must not bring back the old list", ui.value.dispatcharrRecordings.isEmpty())
            // The same refusal is still on screen from the step above, so clear it and wait for a new one.
            toasts.dismissToast()
            c.stopDispatcharrRecording(rec)
            until { toasts.state.value?.message == VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED.name || stops.size > 2 }
            assertEquals(2, stops.size)
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { c.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun aTokenAlreadyStoredByAParallelSignInKeepsTheRecordingsList() = runBlocking {
        val old = SourceSecrets(
            dispatcharrUrl = "https://a.example.com", dispatcharrApiUsername = "demo",
            dispatcharrApiPassword = "pw", dispatcharrApiToken = "tok-1",
        )
        val secretsProvider = InMemorySecretStore().apply { setSecrets("disp-1", old) }
        val http = trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val signIn = path.endsWith("/api/accounts/token/")
            if (signIn) secretsProvider.setSecrets("disp-1", old.copy(dispatcharrApiToken = "tok-2"))
            val body = when {
                signIn -> """{"access":"tok-2"}"""
                path.endsWith("/api/accounts/users/me/") -> """{"id":1,"username":"demo","is_superuser":true,"user_level":10}"""
                else -> """[{"id":12,"channel":2,"title":"Evening News","start_time":1700000100,"end_time":1700003700,"status":"completed"}]"""
            }
            val accepted = signIn || req.header("Authorization") == "Bearer tok-2"
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(if (accepted) 200 else 401)
                .message("fixture").body(body.toResponseBody(null)).build()
        }.build())
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-signin-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val source = PlaylistSourceEntity(
            id = "disp-1", name = "Dispatcharr", sourceType = SourceType.DISPATCHARR.name,
            classificationMode = "CURATED_PASSTHROUGH", enabled = true,
        )
        val ui = FakeUi(MainUiState(sources = listOf(source)))
        val c = DvrController(
            parent = parent, ui = ui, host = FakeHost(), platform = FakePlatform(), secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") }, configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = mainDisp), strings = FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp, nowMs = { NOW_MS },
            sourceSecretProvider = secretsProvider, dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(http)),
        )
        try {
            c.refreshDispatcharrDvr(silent = true)
            withTimeout(10_000) { while (ui.value.dispatcharrRecordings.isEmpty()) delay(10) }
            assertEquals(listOf(12L), ui.value.dispatcharrRecordings.map { it.id })
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { c.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun scheduleDispatcharrRecordingUsesPaddedStartMsForPaddedEndSec() = exercisePaddedRecording(retry = false)

    @Test
    fun retryOfAiringGuideProgramReconcilesTheFirstPostEvenAfterClockAdvances() = exercisePaddedRecording(retry = true)

    private fun exercisePaddedRecording(retry: Boolean) = runTest(dispatcher) {
        val postedBody = java.util.concurrent.atomic.AtomicReference("")
        val now = java.util.concurrent.atomic.AtomicLong(NOW_MS)
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val retrying = java.util.concurrent.atomic.AtomicBoolean()
        val mockOkHttp = trackOkClient(
            okhttp3.OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    if (req.method == "POST" && path.endsWith("/api/channels/recordings/")) {
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        postedBody.set(buf.readUtf8())
                        posts.incrementAndGet()
                    }
                    if (retry && posts.get() > 0 && !retrying.get() && path.endsWith("/api/channels/recordings/")) {
                        // The server started recording, but both the response and the immediate check failed.
                        return@addInterceptor okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(503).message("Busy").body("{}".toResponseBody(null)).build()
                    }
                    val jsonBody = when {
                        retrying.get() && path.endsWith("/api/channels/recordings/") && req.method == "GET" ->
                            """[{"id":99,"channel":42,"channel_name":"Sports HD","title":"Live Game","start_time":1699999990,"end_time":1700003600,"status":"recording"}]"""
                        path.endsWith("/api/accounts/users/me/") ->
                            """{"id":1,"username":"demo","is_superuser":true,"user_level":10}"""
                        path.endsWith("/api/channels/channels/") ->
                            """[{"id":42,"channel_number":"42","name":"Sports HD","tvg_id":"sports.hd"}]"""
                        path.endsWith("/api/channels/recordings/") && req.method == "GET" -> "[]"
                        else -> """{"id":99,"channel":42,"channel_name":"Sports HD","title":"Live Game","start_time":1700000000,"end_time":1700000100,"status":"SCHEDULED","file_url":""}"""
                    }
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(jsonBody.toResponseBody(null))
                        .build()
                }
                .build(),
        )

        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val ch = channel("c-live").copy(sourceId = "disp-1", title = "Sports HD", tvgId = "sports.hd", tvgIdLower = "sports.hd")
        val ui = FakeUi(
            MainUiState(
                sources = listOf(
                    PlaylistSourceEntity(
                        id = "disp-1",
                        name = "Dispatcharr",
                        sourceType = SourceType.DISPATCHARR.name,
                        classificationMode = "CURATED_PASSTHROUGH",
                        enabled = true,
                    ),
                ),
            ),
        )
        val secretsProvider = InMemorySecretStore().apply {
            setSecrets(
                "disp-1",
                SourceSecrets(
                    dispatcharrUrl = "https://example.invalid",
                    dispatcharrApiToken = "tok-demo",
                ),
            )
        }
        val c = DvrController(
            parent = parent,
            ui = ui,
            host = FakeHost(),
            platform = FakePlatform(),
            secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") },
            configMutex = Mutex(),
            toasts = ToastController(parent, mainImmediate = dispatcher),
            strings = FakeStrings,
            ioDispatcher = dispatcher,
            mainImmediate = dispatcher,
            nowMs = { now.get() },
            sourceSecretProvider = secretsProvider,
            dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(mockOkHttp)),
        )

        try {
            if (retry) {
                suspend fun book() = c.scheduleDispatcharrRecording(ch, "Live Game", NOW_MS - 600_000L, NOW_MS + 3_600_000L, 0, 0)
                assertNotNull(book())
                assertEquals(1, posts.get())
                now.addAndGet(45_000L)
                retrying.set(true)
                assertNull(book())
                assertEquals("the existing recording must satisfy the retry", 1, posts.get())
                return@runTest
            }
            // Program started 10 min ago and ended 5 min ago; paddedStartMs clamps to NOW_MS - 10s,
            // so paddedEndSec MUST be >= (paddedStartMs + 60_000L) / 1000L (not startMs + 60_000L!).
            val err = c.scheduleDispatcharrRecording(
                channel = ch,
                title = "Live Game",
                startMs = NOW_MS - 600_000L,
                endMs = NOW_MS - 300_000L,
                prePaddingMin = 0,
                postPaddingMin = 0,
            )
            assertNull(err)
            val expectedStartSec = (NOW_MS - 10_000L) / 1000L
            val expectedEndSec = ((NOW_MS - 10_000L) + 60_000L) / 1000L
            val expectedStartIso = DispatcharrDvrClient.formatIsoUtc(expectedStartSec)
            val expectedEndIso = DispatcharrDvrClient.formatIsoUtc(expectedEndSec)
            val bodyStr = postedBody.get()
            assertTrue(
                "expected $expectedStartIso and $expectedEndIso in payload: $bodyStr",
                bodyStr.contains(expectedStartIso) && bodyStr.contains(expectedEndIso),
            )
        } finally {
            c.onCleared()
            parent.cancel()
        }
    }

    @Test
    fun evaluateAutoDvrRulesRefreshesParentStateDuringEvaluation() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-autodvr-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dvr.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-autodvr-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: DvrController? = null
        try {
            val ch = ChannelEntity(
                channelId = "ch-adult",
                sourceId = "src-1",
                streamRef = "https://example.invalid/adult.ts",
                tvgId = "adult.1",
                tvgIdLower = "adult.1",
                title = "Late Show",
                bucket = "Adult",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = "RAW_PROVIDER_SMART_FILTER",
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(listOf(ch))
            db.autoDvrRuleDao().upsert(
                AutoDvrRuleEntity(
                    id = "rule-1",
                    label = "Late",
                    ruleType = AutoDvrRuleTypes.KEYWORD,
                    matchQuery = "Late",
                    channelId = null,
                    prePaddingMinutes = 0,
                    postPaddingMinutes = 0,
                    enabled = true,
                    createdAtEpochMs = NOW_MS,
                ),
            )
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "adult.1",
                        startEpochSec = (NOW_MS / 1000L) + 600L,
                        endEpochSec = (NOW_MS / 1000L) + 4200L,
                        title = "Late Night Match",
                    ),
                ),
            )

            val ui = FakeUi(
                MainUiState(
                    allEnabledChannels = listOf(ch),
                    sources = db.playlistSourceDao().getAll(),
                    parent = ParentRules(enabled = false),
                ),
            )
            val scheduledAuto = java.util.concurrent.atomic.AtomicInteger(0)
            val platform = object : DvrPlatform by FakePlatform() {
                override suspend fun scheduleAutoDvrRecording(
                    item: Recording,
                    prePaddingMinutes: Int,
                    postPaddingMinutes: Int,
                    trims: List<com.dialbird.app.recording.ScheduledWindowTrim>,
                ) {
                    scheduledAuto.incrementAndGet()
                }
            }
            val nowCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val c = DvrController(
                parent = parent,
                ui = ui,
                host = FakeHost(),
                platform = platform,
                secretStore = FakeSecrets(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = {
                    // Simulate parental lock engaging immediately after `val state = ui.value` was captured.
                    if (nowCalls.getAndIncrement() == 0) {
                        ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false, groups = setOf("Adult"))) }
                    }
                    NOW_MS
                },
            )
            controller = c
            c.evaluateAutoDvrRules()
            val launchedJobs = parent.coroutineContext[Job]?.children?.flatMap { it.children }?.toList().orEmpty()
            assertTrue("evaluateAutoDvrRules must launch a child job", launchedJobs.isNotEmpty())
            withTimeout(10_000) {
                launchedJobs.forEach { it.join() }
            }
            assertTrue(ui.value.parent.restricted)
            assertEquals(0, scheduledAuto.get())
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun addMyTeamsAutoDvrRulesWithNoFollowedTeamsExplainsWhyNothingHappened() = runBlocking {
        // D-48: with no followed teams (or no team list at all) the action used to return silently.
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-myteams-dvr-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dvr.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-myteams-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: DvrController? = null
        try {
            val toasts = ToastController(parent, mainImmediate = mainDisp)
            val c = DvrController(
                parent = parent,
                ui = FakeUi(MainUiState()),
                host = FakeHost(),
                platform = FakePlatform(),
                secretStore = FakeSecrets(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = toasts,
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { NOW_MS },
            )
            controller = c
            c.addMyTeamsAutoDvrRules()
            withTimeout(10_000) {
                while (toasts.state.value?.message != "${VmStringKey.DVR_MY_TEAMS_NONE_ENABLED}") delay(10)
            }
            assertTrue(db.autoDvrRuleDao().getAll().isEmpty())
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                tempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun updateAutoDvrRulePreservesEnabledAndCreatedAt() = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-update-autodvr-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dvr.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-update-rule-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: DvrController? = null
        try {
            val original = AutoDvrRuleEntity(
                id = "r_edit",
                label = "Old Name",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "old show",
                channelId = null,
                prePaddingMinutes = 2,
                postPaddingMinutes = 30,
                enabled = false,
                createdAtEpochMs = 123_456L,
            )
            db.autoDvrRuleDao().upsert(original)
            val c = DvrController(
                parent = parent,
                ui = FakeUi(MainUiState(autoDvrRules = listOf(original))),
                host = FakeHost(),
                platform = FakePlatform(),
                secretStore = FakeSecrets(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { NOW_MS },
            )
            controller = c
            c.updateAutoDvrRule(
                id = "r_edit",
                label = "New Name",
                ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                matchQuery = "new show",
                channelId = "ch_42",
                prePad = 20,
                postPad = 150,
            )
            withTimeout(10_000) {
                while (db.autoDvrRuleDao().getAll().firstOrNull()?.label != "New Name") delay(10)
            }
            val updated = db.autoDvrRuleDao().getAll().single()
            assertEquals("r_edit", updated.id)
            assertEquals("New Name", updated.label)
            assertEquals(AutoDvrRuleTypes.CHANNEL_SHOW, updated.ruleType)
            assertEquals("new show", updated.matchQuery)
            assertEquals("ch_42", updated.channelId)
            assertEquals(15, updated.prePaddingMinutes)
            assertEquals(120, updated.postPaddingMinutes)
            assertFalse(updated.enabled)
            assertEquals(123_456L, updated.createdAtEpochMs)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                tempDir.deleteRecursively()
            }
        }
    }

    /** Runs [block] against a real database whose platform keeps bookings the way the devices do. */
    private fun withRecurringRules(
        rules: List<AutoDvrRuleEntity>,
        onToasts: (ToastController) -> Unit = {},
        block: suspend (DvrController, DialbirdDatabase, List<Recording>, List<String>) -> Unit,
    ) = runBlocking {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-recurring-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dvr.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-recurring-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: DvrController? = null
        try {
            val ch = ChannelEntity(
                channelId = "ch", sourceId = "src-1", streamRef = "https://example.invalid/ch.ts", title = "Channel One",
                visibility = "visible",
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1", name = "Test", sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = "RAW_PROVIDER_SMART_FILTER", enabled = true,
                ),
            )
            db.channelDao().insertBatch(listOf(ch))
            db.autoDvrRuleDao().upsertAll(rules)
            val booked = java.util.concurrent.CopyOnWriteArrayList<Recording>()
            val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
            val platform = object : DvrPlatform by FakePlatform() {
                override suspend fun scheduleAutoDvrRecording(
                    item: Recording,
                    prePaddingMinutes: Int,
                    postPaddingMinutes: Int,
                    trims: List<com.dialbird.app.recording.ScheduledWindowTrim>,
                ) {
                    booked += item
                }

                override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult {
                    removed += item.id
                    db.recordingDao().claimDeleting(item.id)
                    db.recordingDao().dismissClaimedScheduled(item.id)
                    return RecordingRemoveResult.Removed
                }
            }
            val toasts = ToastController(parent, mainImmediate = mainDisp)
            onToasts(toasts)
            val c = DvrController(
                parent = parent,
                ui = FakeUi(MainUiState(allEnabledChannels = listOf(ch), sources = db.playlistSourceDao().getAll())),
                host = FakeHost(),
                platform = platform,
                secretStore = FakeSecrets(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = toasts,
                strings = FakeStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { NOW_MS },
            )
            controller = c
            block(c, db, booked, removed)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = parent,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
                tempDir.deleteRecursively()
            }
        }
    }

    private fun startsOf(rule: AutoDvrRuleEntity): List<Long> =
        AutoDvrRuleEvaluator.expandRecurringOccurrencesUtc(rule, NOW_MS / 1000L).map { it.first * 1000L }

    @Test
    fun aNewRepeatingRuleIsStoredPerDayPatternAndBooked() = withRecurringRules(emptyList()) { c, db, booked, _ ->
        c.saveRecurringRule(
            id = null, label = " ", channelId = "ch", recurrenceRules = RecurringSchedule.rulesForDays(setOf(1, 3)),
            startMinutes = 23 * 60, durationMinutes = 90, prePad = 5, postPad = 10,
        )
        withTimeout(10_000) { while (db.autoDvrRuleDao().getAll().isEmpty()) delay(10) }
        val rows = db.autoDvrRuleDao().getAll()
        withTimeout(10_000) {
            while (!rows.all { row -> startsOf(row).first() in booked.map { it.startMs } }) delay(10)
        }
        assertEquals(setOf("WEEKLY:1", "WEEKLY:3"), rows.map { it.recurrenceRule }.toSet())
        for (row in rows) {
            assertEquals(AutoDvrRuleTypes.RECURRING, row.ruleType)
            assertEquals("Channel One", row.label)
            assertEquals("Channel One", row.matchQuery)
            assertEquals("ch", row.channelId)
            assertEquals(23 * 60, row.recurrenceStartMinutes)
            assertEquals(90, row.recurrenceDurationMinutes)
            assertEquals(5, row.prePaddingMinutes)
            assertEquals(10, row.postPaddingMinutes)
            assertTrue(row.enabled)
        }
    }

    @Test
    fun aRepeatingRuleWithoutAUsableScheduleIsNotStored() = withRecurringRules(emptyList()) { c, db, _, _ ->
        c.addAutoDvrRule(label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show", channelId = "ch")
        fun save(channel: String = "ch", rules: List<String> = listOf("DAILY"), start: Int = 600, duration: Int = 60, id: String? = null) =
            c.saveRecurringRule(id, "Bad", channel, rules, start, duration, 0, 0)
        save(channel = " ")
        save(rules = emptyList())
        save(rules = listOf("WEEKLY:9"))
        save(start = 1440)
        save(duration = 0)
        save(duration = 481)
        save(id = "deleted-meanwhile")
        c.saveRecurringRule(null, "Good", "ch", listOf("DAILY"), 600, 60, 0, 0)
        withTimeout(10_000) { while (db.autoDvrRuleDao().getAll().isEmpty()) delay(10) }
        delay(200)
        assertEquals(listOf("Good"), db.autoDvrRuleDao().getAll().map { it.label })
    }

    @Test
    fun recurringRulesReadLateGuideRatingsAndRefreshExistingBookings() {
        val rule = AutoDvrRuleEntity(
            id = "four-days", label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show",
            channelId = "ch", createdAtEpochMs = 123L, prePaddingMinutes = 0, postPaddingMinutes = 0,
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        withRecurringRules(listOf(rule)) { _, db, _, _ ->
            val start = startsOf(rule)[4]
            val channel = checkNotNull(db.channelDao().getById("ch")).copy(tvgIdLower = "guide.us")
            val later = com.dialbird.app.data.db.EpgProgramEntity(
                sourceId = channel.sourceId, tvgIdLower = "guide.us", title = "CAFÉ",
                startEpochSec = start / 1000, endEpochSec = start / 1000 + 3600, contentRating = "TV-MA",
            )
            db.epgProgramDao().insertBatch(listOf(later))
            val planned = mutableListOf<Recording>()
            suspend fun evaluate() = AutoDvrRuleEvaluator.evaluateAndSchedule(
                rules = listOf(rule), upcomingPrograms = emptyList(), channels = listOf(channel),
                existingRecordings = db.recordingDao().getAll(), nowSec = NOW_MS / 1000, guideDb = db,
                scheduleFn = { item, _, _ -> planned.add(item) },
            )
            evaluate()
            val booking = planned.first { it.startMs == start }
            assertEquals(rule.id, booking.autoRuleId)
            assertEquals("TV-MA", booking.contentRating)
            db.recordingDao().insert(booking.copy(contentRating = ""))
            evaluate()
            assertEquals("TV-MA", db.recordingDao().find(booking.id)?.contentRating)
            assertEquals("guide.us", db.epgProgramDao().searchDistinctEpgChannels("café").single().tvgId)
        }
    }

    @Test
    fun movingARepeatingRuleReplacesItsUpcomingBookings() {
        val old = AutoDvrRuleEntity(
            id = "rule", label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show", channelId = "ch",
            prePaddingMinutes = 2, postPaddingMinutes = 0, createdAtEpochMs = 123L,
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        withRecurringRules(listOf(old)) { c, db, booked, removed ->
            val oldStart = startsOf(old)[1]
            fun booking(id: String, title: String, rawStart: Long) = Recording(
                id = id, channelId = "ch", sourceId = "src-1", channelTitle = "Channel One", groupKey = "", feedKey = "",
                title = title, startMs = rawStart - 120_000L, endMs = rawStart + 3_600_000L, prePaddingMinutes = 2,
            )
            db.recordingDao().insert(booking("from-rule", "Show", oldStart).copy(autoRuleId = old.id))
            db.recordingDao().insert(booking("by-hand", "Show", oldStart + 5 * 3_600_000L))

            // Half an hour later, so the old booking overlaps the new time.
            c.saveRecurringRule("rule", "Show", "ch", listOf("DAILY"), 630, 60, 2, 0)
            withTimeout(10_000) { while (booked.size < 5) delay(10) }

            assertEquals(listOf("from-rule"), removed)
            assertNull(db.recordingDao().find("from-rule"))
            assertEquals(Recording.SCHEDULED, db.recordingDao().find("by-hand")?.status)
            val saved = db.autoDvrRuleDao().getAll().single()
            assertEquals(old.copy(recurrenceStartMinutes = 630), saved)
            assertTrue(startsOf(saved)[1] in booked.map { it.startMs })
        }
    }

    @Test
    fun movingADisabledRepeatingRuleReplacesItsBookingsOnceItIsEnabledAgain() {
        val old = AutoDvrRuleEntity(
            id = "rule", label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show", channelId = "ch",
            prePaddingMinutes = 0, postPaddingMinutes = 0, createdAtEpochMs = 123L,
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        withRecurringRules(listOf(old)) { c, db, booked, removed ->
            val oldStart = startsOf(old)[1]
            db.recordingDao().insert(
                Recording(
                    id = "from-rule", autoRuleId = old.id, channelId = "ch", sourceId = "src-1", channelTitle = "Channel One", groupKey = "", feedKey = "",
                    title = "Show", startMs = oldStart, endMs = oldStart + 3_600_000L,
                ),
            )
            c.toggleAutoDvrRule("rule", false)
            withTimeout(10_000) { while (db.autoDvrRuleDao().getEnabled().isNotEmpty()) delay(10) }
            assertEquals(Recording.SCHEDULED, db.recordingDao().find("from-rule")?.status)

            // A new name and padding keep the booking: nothing would book it again while the rule is off.
            c.saveRecurringRule("rule", "Renamed", "ch", listOf("DAILY"), 600, 60, 5, 5)
            withTimeout(10_000) { while (db.recordingDao().find("from-rule")?.title != "Renamed") delay(10) }
            assertEquals(Recording.SCHEDULED, db.recordingDao().find("from-rule")?.status)
            assertEquals(oldStart, db.recordingDao().find("from-rule")?.startMs)
            assertTrue(removed.isEmpty())

            // Half an hour later, so the old booking overlaps the new time.
            c.saveRecurringRule("rule", "Show", "ch", listOf("DAILY"), 630, 60, 0, 0)
            withTimeout(10_000) { while (db.recordingDao().find("from-rule") != null) delay(10) }
            assertEquals(listOf("from-rule"), removed)
            assertTrue(booked.isEmpty())

            c.toggleAutoDvrRule("rule", true)
            val newStart = startsOf(old.copy(recurrenceStartMinutes = 630))[1]
            withTimeout(10_000) { while (booked.none { it.startMs == newStart }) delay(10) }
            assertEquals(old.copy(recurrenceStartMinutes = 630), db.autoDvrRuleDao().getAll().single())
        }
    }

    @Test
    fun aRepeatingRuleThatOverlapsAnotherOneCannotBeEnabled() {
        fun rule(id: String, label: String, recurrence: String, start: Int, enabled: Boolean) = AutoDvrRuleEntity(
            id = id, label = label, ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = label, channelId = "ch",
            enabled = enabled, recurrenceRule = recurrence, recurrenceStartMinutes = start, recurrenceDurationMinutes = 60,
        )
        val early = rule("early", "Early news", "DAILY", 600, enabled = true)
        val late = rule("late", "Late news", "WEEKDAYS", 630, enabled = false)
        lateinit var toasts: ToastController
        withRecurringRules(listOf(early, late), onToasts = { toasts = it }) { c, db, booked, _ ->
            suspend fun enabledIds() = db.autoDvrRuleDao().getEnabled().map { it.id }

            c.toggleAutoDvrRule("late", true)
            withTimeout(10_000) {
                while (toasts.state.value?.message != "${VmStringKey.RECURRING_ERR_OVERLAP}:Early news") delay(10)
            }
            assertEquals(listOf("early"), enabledIds())
            assertTrue(booked.isEmpty())

            c.toggleAutoDvrRule("early", false)
            withTimeout(10_000) { while (enabledIds().isNotEmpty()) delay(10) }
            c.toggleAutoDvrRule("late", true)
            withTimeout(10_000) { while (enabledIds() != listOf("late")) delay(10) }
        }
    }

    @Test
    fun savingAnUnchangedRepeatingRuleKeepsItsBookings() {
        val rule = AutoDvrRuleEntity(
            id = "rule", label = "Show", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "Show", channelId = "ch",
            prePaddingMinutes = 0, postPaddingMinutes = 0, createdAtEpochMs = 123L,
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        withRecurringRules(listOf(rule)) { c, db, booked, removed ->
            val start = startsOf(rule)[1]
            db.recordingDao().insert(
                Recording(
                    id = "kept", channelId = "ch", sourceId = "src-1", channelTitle = "Channel One", groupKey = "", feedKey = "",
                    title = "Show", startMs = start, endMs = start + 3_600_000L,
                ),
            )
            c.saveRecurringRule("rule", "Show", "ch", listOf("DAILY"), 600, 60, 0, 0)
            withTimeout(10_000) { while (booked.isEmpty()) delay(10) }
            assertEquals(emptyList<String>(), removed)
            assertFalse(start in booked.map { it.startMs })
        }
    }

    @Test
    fun aRuleForAJellyfinTunerChannelIsRefusedAndAnOlderOneCanOnlyBeTurnedOffOrDeleted() {
        fun rule(id: String, type: String, enabled: Boolean) = AutoDvrRuleEntity(
            id = id, label = id, ruleType = type, matchQuery = "Show", channelId = "tuner", enabled = enabled, createdAtEpochMs = 1L,
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        val on = rule("on", AutoDvrRuleTypes.KEYWORD, enabled = true)
        val off = rule("off", AutoDvrRuleTypes.RECURRING, enabled = false)
        lateinit var toasts: ToastController
        withRecurringRules(listOf(on, off), onToasts = { toasts = it }) { c, db, booked, _ ->
            db.channelDao().insertBatch(
                listOf(ChannelEntity(channelId = "tuner", sourceId = SourceType.JELLYFIN_LIVE_SOURCE_ID, streamRef = "jellyfin:a", title = "Tuner")),
            )
            val types = listOf(AutoDvrRuleTypes.CHANNEL_SHOW, AutoDvrRuleTypes.KEYWORD, AutoDvrRuleTypes.TEAM)
            val attempts = types.flatMap { type ->
                listOf(
                    "add $type" to { c.addAutoDvrRule("New", type, "Show", "tuner") },
                    "update $type" to { c.updateAutoDvrRule("on", "New", type, "Show", "tuner") },
                )
            } + listOf(
                "new repeating" to { c.saveRecurringRule(null, "New", "tuner", listOf("DAILY"), 600, 60, 0, 0) },
                "edited repeating" to { c.saveRecurringRule("off", "New", "tuner", listOf("DAILY"), 630, 60, 0, 0) },
                "enable" to { c.toggleAutoDvrRule("off", true) },
            )
            for ((name, attempt) in attempts) {
                toasts.dismissToast()
                attempt()
                val told = withTimeoutOrNull(5_000) {
                    while (toasts.state.value?.message != VmStringKey.ERR_RECORDING_JELLYFIN_LIVE.name) delay(10)
                }
                assertNotNull(name, told)
                assertEquals(name, setOf(on, off), db.autoDvrRuleDao().getAll().toSet())
            }
            assertTrue(booked.isEmpty())

            c.toggleAutoDvrRule("on", false)
            withTimeout(10_000) { while (db.autoDvrRuleDao().getEnabled().isNotEmpty()) delay(10) }
            c.updateAutoDvrRule("on", "Anywhere", AutoDvrRuleTypes.KEYWORD, "Show", null)
            withTimeout(10_000) { while (db.autoDvrRuleDao().getAll().none { it.label == "Anywhere" && it.channelId == null }) delay(10) }
            c.deleteAutoDvrRule("off")
            withTimeout(10_000) { while (db.autoDvrRuleDao().getAll().map { it.id } != listOf("on")) delay(10) }
        }
    }

    @Test
    fun dispatcharrInvalidateDropsRecordingsAndPrivilegesWhenDisabledOrDeleted() = runBlocking {
        val creds = SourceSecrets(
            dispatcharrUrl = "https://a.example.com",
            dispatcharrApiUsername = "demo",
            dispatcharrApiPassword = "pw",
            dispatcharrApiToken = "tok-1",
        )
        val secretsProvider = InMemorySecretStore().apply { setSecrets("disp-1", creds) }
        val http = trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val body = when {
                path.endsWith("/api/accounts/users/me/") ->
                    """{"id":1,"username":"demo","is_superuser":true,"user_level":10}"""
                path.endsWith("/api/channels/recordings/") ->
                    """[{"id":12,"channel":2,"channel_name":"News","title":"Evening News","start_time":1700000100,"end_time":1700003700,"status":"recording"}]"""
                else -> "{}"
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody(null)).build()
        }.build())
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-inv-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val src = PlaylistSourceEntity(
            id = "disp-1",
            name = "Dispatcharr",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val ui = FakeUi(MainUiState(sources = listOf(src)))
        val toasts = ToastController(parent, mainImmediate = mainDisp)
        val c = DvrController(
            parent = parent, ui = ui, host = FakeHost(), platform = FakePlatform(), secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") }, configMutex = Mutex(), toasts = toasts, strings = FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp, nowMs = { NOW_MS },
            sourceSecretProvider = secretsProvider, dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(http)),
        )
        try {
            c.refreshDispatcharrDvr(silent = true)
            withTimeout(10_000) { while (ui.value.dispatcharrRecordings.size != 1 || ui.value.isSyncingDispatcharrDvr) delay(10) }
            assertEquals(com.dialbird.app.data.ingest.DispatcharrDvrPrivilege.MANAGE, ui.value.dispatcharrDvrPrivilegesBySource["disp-1"])

            // Disabled source drops cached recordings, scopes, and privileges.
            ui.update { it.copy(sources = listOf(src.copy(enabled = false))) }
            c.invalidateDispatcharrCredentialCache("disp-1")
            assertTrue(ui.value.dispatcharrRecordings.isEmpty())
            assertFalse("disp-1" in ui.value.dispatcharrDvrPrivilegesBySource)
            assertNull(c.dispatcharrProgressId(DispatcharrServerRecording(id = 12, sourceId = "disp-1", channelId = 2)))

            // Re-enable, repopulate, then delete source + secrets completely (current == null path).
            ui.update { it.copy(sources = listOf(src)) }
            c.refreshDispatcharrDvr(silent = true)
            withTimeout(10_000) { while (ui.value.dispatcharrRecordings.size != 1 || ui.value.isSyncingDispatcharrDvr) delay(10) }
            ui.update { it.copy(sources = emptyList()) }
            secretsProvider.deleteSecrets("disp-1")
            c.invalidateDispatcharrCredentialCache("disp-1")
            assertTrue(ui.value.dispatcharrRecordings.isEmpty())
            assertFalse("disp-1" in ui.value.dispatcharrDvrPrivilegesBySource)
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { c.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun scheduleDispatcharrRecordingAdvancesPersistedTokenAcrossMultipleJwtRefreshes() = runBlocking {
        val creds = SourceSecrets(
            dispatcharrUrl = "https://a.example.com",
            dispatcharrApiUsername = "demo",
            dispatcharrApiPassword = "pw",
            dispatcharrApiToken = "tok-0",
        )
        val secretsProvider = InMemorySecretStore().apply { setSecrets("disp-1", creds) }
        val issued = java.util.concurrent.atomic.AtomicInteger(0)
        val http = trackOkClient(okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val auth = req.header("Authorization")
            fun resp(code: Int, body: String) = okhttp3.Response.Builder()
                .request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(code).message(if (code in 200..299) "OK" else "Err")
                .body(body.toResponseBody(null)).build()
            when {
                path.endsWith("/api/accounts/token/") -> {
                    val next = issued.incrementAndGet()
                    resp(200, """{"access":"tok-$next"}""")
                }
                path.endsWith("/api/accounts/users/me/") ->
                    if (auth == "Bearer tok-1" || auth == "Bearer tok-3") resp(200, """{"id":1,"user_level":10}""") else resp(401, "{}")
                path.endsWith("/api/channels/channels/") ->
                    if (auth == "Bearer tok-2") resp(200, """[{"id":42,"name":"News 42","channel_number":"42"}]""") else resp(401, "{}")
                path.endsWith("/api/channels/recordings/") && req.method == "GET" ->
                    if (auth == "Bearer tok-3") resp(200, "[]") else resp(401, "{}")
                path.endsWith("/api/channels/recordings/") && req.method == "POST" ->
                    if (auth == "Bearer tok-3") {
                        resp(201, """{"id":99,"channel":42,"channel_name":"News 42","title":"Show","start_time":1700000100,"end_time":1700003700,"status":"scheduled"}""")
                    } else {
                        resp(401, "{}")
                    }
                else -> resp(404, "{}")
            }
        }.build())
        val channel = ChannelEntity(
            channelId = com.dialbird.app.data.mapping.SmartChannelMapper.makeDeterministicChannelId("disp-1", "dsp:xc:42"),
            sourceId = "disp-1",
            streamRef = "https://a.example.com/live/u/p/42",
            title = "News 42",
            bucket = "News",
        )
        val src = PlaylistSourceEntity(
            id = "disp-1",
            name = "Dispatcharr",
            sourceType = SourceType.DISPATCHARR.name,
            classificationMode = "CURATED_PASSTHROUGH",
            enabled = true,
        )
        val host = FakeHost().apply { raw[channel.channelId] = channel }
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-jwt-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val ui = FakeUi(MainUiState(sources = listOf(src), allEnabledChannels = listOf(channel)))
        val toasts = ToastController(parent, mainImmediate = mainDisp)
        val c = DvrController(
            parent = parent, ui = ui, host = host, platform = FakePlatform(), secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") }, configMutex = Mutex(), toasts = toasts, strings = FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp, nowMs = { NOW_MS },
            sourceSecretProvider = secretsProvider, dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(http)),
        )
        try {
            val err = c.scheduleDispatcharrRecording(channel, "Show", NOW_MS + 100_000L, NOW_MS + 3_700_000L, 0, 0)
            assertNull("expected schedule success, got: $err", err)
            assertEquals(3, issued.get())
            assertEquals("tok-3", secretsProvider.getSecrets("disp-1").dispatcharrApiToken)
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { c.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun canAccessDispatcharrRecordingFallsBackToChannelIdWhenChannelNameIsBlank() = runBlocking {
        val allowedCh = ChannelEntity(
            channelId = com.dialbird.app.data.mapping.SmartChannelMapper.makeDeterministicChannelId("disp-1", "dsp:xc:42"),
            sourceId = "disp-1",
            streamRef = "https://a.example.com/live/u/p/42",
            title = "Kids Channel",
            bucket = "Kids",
        )
        val blockedCh = ChannelEntity(
            channelId = com.dialbird.app.data.mapping.SmartChannelMapper.makeDeterministicChannelId("disp-1", "dsp:xc:77"),
            sourceId = "disp-1",
            streamRef = "https://a.example.com/live/u/p/77",
            title = "Late Night",
            bucket = "Adult",
        )
        val host = FakeHost().apply {
            raw[allowedCh.channelId] = allowedCh
            raw[blockedCh.channelId] = blockedCh
            blockedIds = setOf(blockedCh.channelId)
        }
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("dvr-disp-fallback-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val ui = FakeUi(
            MainUiState(
                activeProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true, allowedGroupsJson = """["Kids"]"""),
                allEnabledChannels = listOf(allowedCh, blockedCh),
            ),
        )
        val toasts = ToastController(parent, mainImmediate = mainDisp)
        val c = DvrController(
            parent = parent, ui = ui, host = host, platform = FakePlatform(), secretStore = FakeSecrets(),
            dbProvider = { error("no Room needed") }, configMutex = Mutex(), toasts = toasts, strings = FakeStrings,
            ioDispatcher = Dispatchers.IO, mainImmediate = mainDisp, nowMs = { NOW_MS },
        )
        try {
            assertTrue(c.canAccessDispatcharrRecording(DispatcharrServerRecording(id = 1, sourceId = "disp-1", channelId = 42, channelName = "", title = "Cartoons")))
            assertFalse(c.canAccessDispatcharrRecording(DispatcharrServerRecording(id = 2, sourceId = "disp-1", channelId = 77, channelName = "", title = "Movies")))
            assertFalse(c.canAccessDispatcharrRecording(DispatcharrServerRecording(id = 3, sourceId = "disp-1", channelId = 999, channelName = "", title = "Unknown")))
        } finally {
            withContext(NonCancellable) {
                withContext(mainDisp) { c.onCleared() }
                parent.coroutineContext[Job]?.cancelAndJoin()
            }
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
