package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.PendingForceRemoveRecording
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DvrControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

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
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ) = allows && channel.channelId !in blockedIds
        override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = raw
        override fun enabledChannelsById(): Map<String, ChannelEntity> = emptyMap()
        override fun rawChannelsByFeedKey(): Map<String, List<ChannelEntity>> = emptyMap()
        override fun rawChannelsByNormTitle(): Map<String, List<ChannelEntity>> = emptyMap()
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
        override fun isSafTreeWritable(treeUri: String): Boolean { fail("unexpected"); return false }
        override fun persistSafTreeUri(treeUri: String): Boolean { fail("unexpected"); return false }
        override fun saveSafTreeUri(treeUri: String) { fail("unexpected") }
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
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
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
    fun addRecordingReturnsSchedulerValidationMessage() = runTest(dispatcher) {
        val e = env()
        e.platform.scheduleError = IllegalStateException("overlap")
        assertEquals("overlap", e.c.addRecording(channel(), "Show", NOW_MS, NOW_MS + 1))
        e.platform.scheduleError = RuntimeException("io")
        assertEquals("${VmStringKey.ERR_RECORDING_SCHEDULE_FAILED}", e.c.addRecording(channel(), "Show", NOW_MS, NOW_MS + 1))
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
        e.c.addMyTeamsAutoDvrRules()
        e.c.toggleAutoDvrRule("id", true)
        e.c.deleteAutoDvrRule("id")
        e.c.saveSmbDvrConfig(true, "192.168.1.10", "Media", "", "u", "p", false)
        e.c.testSmbDvrConnection()
        e.c.clearSmbDvrConfig()
        runCurrent()
        assertEquals(7, e.host.settingsOpened)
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
    fun lockingOnlyGatesRecordingsOnLockedChannels() = runTest(dispatcher) {
        val e = env(MainUiState(parent = restricted))
        e.host.raw["c1"] = channel("c1")
        e.host.raw["c2"] = channel("c2")
        e.c.stopRecording(recording("c2"))
        assertEquals("c2 is not on the lock list", listOf("rec-c2"), e.platform.stopped)
        e.c.stopRecording(recording("c1"))
        assertEquals(listOf("rec-c2"), e.platform.stopped)
        assertTrue(e.c.canAccessRecording(recording("c2")))
        assertFalse(e.c.canAccessRecording(recording("c1")))
        e.ui.update { it.copy(parent = restricted.copy(unlocked = true)) }
        assertTrue(e.c.canAccessRecording(recording("c1")))
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
