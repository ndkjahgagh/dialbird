package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.shutdownForTest
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.vm.dvr.removeObsoleteRecordingProgress
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.dvr.SmbDvrDelegate
import com.dialbird.app.vod.VodCatalogItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Dedicated P0/P1/P2/P3 regression tests for [ExternalProfilePolicy], [DvrController],
 * and [UxPersonalizationAndDiagnosticsController] using distinct Main/IO/Default threads.
 */
class DvrAndUxRemediationTest {

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeDvrHost : DvrHost {
        val raw = mutableMapOf<String, ChannelEntity>()
        override fun openSettings() = Unit
        override fun refreshActiveConfiguredSecrets() = Unit
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = raw[channel.channelId] ?: channel
        override suspend fun strictestBroadcastRating(channel: ChannelEntity, startSec: Long, endSec: Long): String = ""
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
            profile: UserProfileEntity,
        ): Boolean = true
        override fun catalogIndex() = com.dialbird.app.store.CatalogIndex(raw.values.toList())
    }

    private class FakeDvrPlatform : DvrPlatform {
        val scheduled = CopyOnWriteArrayList<Recording>()
        var removeResult: RecordingRemoveResult = RecordingRemoveResult.Removed
        override fun putDvrPadding(pre: Int, post: Int) = Unit
        override fun putCommercialSkipMode(mode: CommercialSkipMode) = Unit
        override fun putCommercialJumpSec(sec: Int) = Unit
        override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording {
            scheduled.add(item)
            return item
        }
        override fun stopRecordingService(recordingId: String) = Unit
        override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult = removeResult
        override fun clearSafTreeUri() = Unit
        override fun isSafTreeWritable(treeUri: String): Boolean = true
        override fun persistSafTreeUri(treeUri: String): Boolean = true
        override fun saveSafTreeUri(treeUri: String) = Unit
        override fun describeConfiguredTree(): String? = "USB"
        override fun resolvePlaybackUris(item: Recording): List<String> = emptyList()
        override fun isChasePlayReady(item: Recording): Boolean = false
        override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult = SmbTestResult(ok = true, encrypted = true)
    }

    private class FakeSmbSecrets : SmbDvrSecretStore {
        var cfg = SmbDvrConfig()
        override fun getSmbDvrConfig(): SmbDvrConfig = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cfg = SmbDvrConfig() }
    }

    private class FakeTmdbSecrets : TmdbSecretStore {
        var cfg = TmdbConfig()
        override fun getTmdbConfig(): TmdbConfig = cfg
        override fun setTmdbConfig(config: TmdbConfig) { cfg = config }
        override fun clearTmdbConfig() { cfg = TmdbConfig() }
    }

    private open class FakeUxHost : UxPersonalizationHost {
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isHostForeground(): Boolean = true
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = true
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String = channel.title
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = channel
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
        ): Boolean = false
        override fun canAccessRecording(recording: Recording): Boolean = true
        override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String = item.categoryName
        override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String = item.libraryViewName
        override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) = Unit
        override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) = Unit
        override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) = Unit
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? = StreamDiagnosticsSnapshot.EMPTY
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun activeVodCaptionScopeKey(): String? = null
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = CaptionStylePrefs()
    }

    @Test
    fun p1_02_p2_09_externalProfilePolicyBlocksHiddenPoolAndImportFallbackAndCachesSnapshot(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-extpolicy-p1-02-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        try {
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s1",
                    name = "IPTV",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = "CURATED_PASSTHROUGH",
                    enabled = true,
                ),
            )
            val visCh = ChannelEntity(channelId = "c-vis", sourceId = "s1", streamRef = "https://example.invalid/v.ts", title = "Visible", visibility = "visible")
            val standbyCh = ChannelEntity(channelId = "c-stby", sourceId = "s1", streamRef = "https://example.invalid/s.ts", title = "Standby", visibility = "standby")
            val hiddenPoolCh = ChannelEntity(channelId = "c-hp", sourceId = "s1", streamRef = "https://example.invalid/hp.ts", title = "Hidden Pool", visibility = "hidden_pool")
            val importFallbackCh = ChannelEntity(channelId = "c-if", sourceId = "s1", streamRef = "https://example.invalid/if.ts", title = "Import Fallback", visibility = "import_fallback")
            db.channelDao().insertBatch(listOf(visCh, standbyCh, hiddenPoolCh, importFallbackCh))

            val policy = ExternalProfilePolicy.load(db, UserProfileEntity.DEFAULT_ID, ParentalControls(InMemoryPreferencesStore()))
            assertTrue(policy.allowsChannel(visCh))
            assertTrue(policy.allowsChannel(standbyCh))
            assertFalse(policy.allowsChannel(hiddenPoolCh), "hidden_pool must be blocked")
            assertFalse(policy.allowsChannel(importFallbackCh), "import_fallback must be blocked")

            assertTrue(policy.allowsChannelSnapshot(visCh, null, SourceType.M3U_PLAYLIST.name))
            assertFalse(policy.allowsChannelSnapshot(hiddenPoolCh, null, SourceType.M3U_PLAYLIST.name))
            assertFalse(policy.allowsChannelSnapshot(importFallbackCh, null, SourceType.M3U_PLAYLIST.name))

            val visRec = Recording(id = "r1", channelId = "c-vis", sourceId = "s1", channelTitle = "Visible", groupKey = "News", feedKey = "vis", title = "News", startMs = 1L, endMs = 2L)
            val hpRec = Recording(id = "r2", channelId = "c-hp", sourceId = "s1", channelTitle = "Hidden Pool", groupKey = "News", feedKey = "hp", title = "Hidden", startMs = 1L, endMs = 2L)
            val ifRec = Recording(id = "r3", channelId = "c-if", sourceId = "s1", channelTitle = "Import Fallback", groupKey = "News", feedKey = "if", title = "Fallback", startMs = 1L, endMs = 2L)
            val filtered = listOf(visRec, hpRec, ifRec).filter { policy.allowsRecording(it) }
            assertEquals(listOf("r1"), filtered.map { it.id })
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun p0_05_p1_03_p1_25_dvrControllerEnforcesGuardsAllProfileDeleteAndTransientPreservation(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-dvr-remed-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("test-dvr-remed-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var http: OkHttpClient? = null
        var controller: DvrController? = null
        try {
            val ch = ChannelEntity(channelId = "ch-1", sourceId = "disp-1", streamRef = "https://example.invalid/ch1.ts", title = "News HD", bucket = "News")
            val src = PlaylistSourceEntity(
                id = "disp-1",
                name = "Dispatcharr",
                sourceType = SourceType.DISPATCHARR.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            val failRefresh = AtomicBoolean(false)
            val transientAttempted = AtomicBoolean(false)
            val revokeListStatus = AtomicInteger(0)
            val revokeAuthStatus = AtomicInteger(0)
            val failOpenB = AtomicBoolean(false)
            val okHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val authStatus = revokeAuthStatus.get()
                if (authStatus != 0 && path.endsWith("/api/accounts/users/me/")) {
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(authStatus)
                        .message("Unauthorized")
                        .body("{}".toResponseBody(null))
                        .build()
                }
                if (failRefresh.get() && path.endsWith("/api/channels/recordings/")) {
                    transientAttempted.set(true)
                    throw IOException("Simulated transient timeout")
                }
                val listStatus = revokeListStatus.get()
                if (listStatus != 0 && path.endsWith("/api/channels/recordings/")) {
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(listStatus)
                        .message("Forbidden")
                        .body("{}".toResponseBody(null))
                        .build()
                }
                if (failOpenB.get() && path.endsWith("/api/channels/recordings/20/")) {
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Unavailable")
                        .body("{}".toResponseBody(null))
                        .build()
                }
                val body = when {
                    path.endsWith("/api/accounts/users/me/") -> """{"user_level":10}"""
                    path.endsWith("/api/channels/recordings/") -> """[
                        {"id":10,"channel":1,"channel_name":"News HD","title":"Evening News","status":"completed","start_time":"2026-01-01T00:00:00Z","file_url":"https://server.invalid/10.ts"},
                        {"id":20,"channel":1,"channel_name":"News HD","title":"Second News","status":"completed","start_time":"2026-01-01T01:00:00Z","file_url":"https://server.invalid/20.ts"}
                    ]"""
                    path.endsWith("/api/channels/recordings/10/") ->
                        """{"id":10,"channel":1,"channel_name":"News HD","title":"Evening News","status":"completed","start_time":"2026-01-01T00:00:00Z","file_url":"https://server.invalid/10.ts"}"""
                    else -> "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(null))
                    .build()
            }.build().also { http = it }
            val secrets = InMemorySecretStore().apply {
                setSecrets("disp-1", SourceSecrets(dispatcharrUrl = "https://server.invalid", dispatcharrApiToken = "tok"))
            }
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                ),
            )
            val platform = FakeDvrPlatform()
            val host = FakeDvrHost().apply { raw[ch.channelId] = ch }
            val created = DvrController(
                parent = scope,
                ui = ui,
                host = host,
                platform = platform,
                secretStore = FakeSmbSecrets(),
                dbProvider = { db },
                configMutex = Mutex(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                sourceSecretProvider = secrets,
                dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(okHttp)),
            )
            controller = created

            // P0-05: DVR disabled, locked placeholder, and Kids mode fail fast on addRecording & scheduleDispatcharrRecording.
            ui.update { it.copy(enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = false)) }
            assertNotNull(created.addRecording(ch, "Show", 10_000L, 20_000L))
            assertNotNull(created.scheduleDispatcharrRecording(ch, "Show", 10_000L, 20_000L))
            ui.update {
                it.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                    activeProfile = ProfileController.lockedPlaceholderProfile(),
                )
            }
            assertNotNull(created.addRecording(ch, "Show", 10_000L, 20_000L))
            assertNotNull(created.scheduleDispatcharrRecording(ch, "Show", 10_000L, 20_000L))
            assertTrue(platform.scheduled.isEmpty())

            // P0-05: Adult-titled Dispatcharr recording hidden in Kids mode via canAccessDispatcharrRecording.
            val adultTitledRec = DispatcharrServerRecording(
                id = 99L,
                channelId = 1,
                channelName = "News HD",
                title = "XXX Late Night",
                status = DispatcharrRecordingStatus.COMPLETED,
                fileUrl = "https://server.invalid/99.ts",
                sourceId = "disp-1",
            )
            ui.update { it.copy(activeProfile = UserProfileEntity(id = "kid", name = "Kid", isKidsProfile = true)) }
            assertFalse(created.canAccessDispatcharrRecording(adultTitledRec))

            // Restore unlocked adult profile.
            ui.update { it.copy(activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default")) }

            // P1-03: removeRecording deletes recording progress across ALL profiles, not just "default".
            val recItem = Recording(id = "rec-del-1", channelId = ch.channelId, sourceId = "disp-1", channelTitle = ch.title, groupKey = "News", feedKey = "news", title = "News", startMs = 1L, endMs = 2L)
            val progKey = PlaybackProgressEntity.buildKey("recording", recItem.id)
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = progKey,
                    itemType = "recording",
                    itemId = recItem.id,
                    title = "News",
                    channelId = ch.channelId,
                    positionMs = 15_000L,
                    durationMs = 60_000L,
                    updatedAtEpochMs = 100L,
                    profileId = UserProfileEntity.DEFAULT_ID,
                ),
            )
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = progKey,
                    itemType = "recording",
                    itemId = recItem.id,
                    title = "News",
                    channelId = ch.channelId,
                    positionMs = 20_000L,
                    durationMs = 60_000L,
                    updatedAtEpochMs = 100L,
                    profileId = "prof_other",
                ),
            )
            val retained = recItem.copy(status = Recording.PARTIAL)
            db.recordingDao().upsert(retained)
            assertNull(db.removeObsoleteRecordingProgress(recItem.copy(status = Recording.SCHEDULED)))
            assertEquals(20_000L, db.playbackProgressDao().getByKey(progKey, "prof_other")?.positionMs)
            // List-only removal of the external prefix changes both profiles' playback offsets.
            val split = retained.copy(safDocumentUri = "content://disconnected/first.ts")
            val cleared = checkNotNull(db.removeObsoleteRecordingProgress(split))
            assertEquals(setOf("prof_other", UserProfileEntity.DEFAULT_ID), cleared.map { it.profileId }.toSet())
            assertNull(db.playbackProgressDao().getByKey(progKey, UserProfileEntity.DEFAULT_ID))
            assertNull(db.playbackProgressDao().getByKey(progKey, "prof_other"))
            db.recordingDao().deleteIdle(retained.id)
            cleared.forEach { db.playbackProgressDao().upsert(it) }
            created.removeRecording(recItem)
            withTimeout(5_000) {
                while (db.playbackProgressDao().getByKey(progKey, "prof_other") != null) delay(10)
            }
            assertNull(db.playbackProgressDao().getByKey(progKey, UserProfileEntity.DEFAULT_ID))
            assertNull(db.playbackProgressDao().getByKey(progKey, "prof_other"))

            // P1-25: Transient network timeout during Dispatcharr refresh preserves prior recordings.
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (ui.value.dispatcharrRecordings.size != 2 || ui.value.isSyncingDispatcharrDvr) delay(10) }
            transientAttempted.set(false)
            failRefresh.set(true)
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (!transientAttempted.get() || ui.value.isSyncingDispatcharrDvr) delay(10) }
            assertEquals(2, ui.value.dispatcharrRecordings.size, "transient error must preserve cached Dispatcharr recordings")

            // P1-25: 403 on listRecordings (revoked permissions) MUST purge cached recordings and downgrade privilege to NONE.
            failRefresh.set(false)
            revokeListStatus.set(403)
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (ui.value.dispatcharrRecordings.isNotEmpty() || ui.value.isSyncingDispatcharrDvr) delay(10) }
            assertTrue(ui.value.dispatcharrRecordings.isEmpty(), "403 must purge stale cached Dispatcharr recordings")
            assertEquals(DispatcharrDvrPrivilege.NONE, ui.value.dispatcharrDvrPrivilegesBySource["disp-1"])

            // Restore recordings, then verify 401 on authenticateAndCheckCapability also purges cached recordings and sets NONE.
            revokeListStatus.set(0)
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (ui.value.dispatcharrRecordings.size != 2 || ui.value.isSyncingDispatcharrDvr) delay(10) }
            revokeAuthStatus.set(401)
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (ui.value.dispatcharrRecordings.isNotEmpty() || ui.value.isSyncingDispatcharrDvr) delay(10) }
            assertTrue(ui.value.dispatcharrRecordings.isEmpty(), "401 must purge stale cached Dispatcharr recordings")
            assertEquals(DispatcharrDvrPrivilege.NONE, ui.value.dispatcharrDvrPrivilegesBySource["disp-1"])

            // Restore recordings before testing openDispatcharrPlayback isolation.
            revokeAuthStatus.set(0)
            created.refreshDispatcharrDvr(silent = true)
            withTimeout(5_000) { while (ui.value.dispatcharrRecordings.size != 2 || ui.value.isSyncingDispatcharrDvr) delay(10) }

            // P1-25: Failed openDispatcharrPlayback(B) must NOT clobber active playback session A.
            val recA = ui.value.dispatcharrRecordings.first { it.id == 10L }
            val recB = ui.value.dispatcharrRecordings.first { it.id == 20L }
            val sessionA = checkNotNull(created.openDispatcharrPlayback(recA, UserProfileEntity.DEFAULT_ID, restart = false))
            assertTrue(created.isDispatcharrPlaybackCurrent(sessionA))
            failOpenB.set(true)
            assertNull(created.openDispatcharrPlayback(recB, UserProfileEntity.DEFAULT_ID, restart = false))
            assertTrue(created.isDispatcharrPlaybackCurrent(sessionA), "failed open of B must not invalidate active session A")

            // P1-25: shutdownForModuleDisabled clears Dispatcharr state cleanly.
            created.shutdownForModuleDisabled()
            assertTrue(ui.value.dispatcharrRecordings.isEmpty())
            assertFalse(created.isDispatcharrPlaybackCurrent(sessionA))

            // P3-07: SmbDvrDelegate password safety helper works standalone without DialbirdStore circular import.
            val storedCfg = SmbDvrConfig(enabled = true, host = "192.168.1.5", share = "dvr", username = "u", password = "pw")
            assertEquals(
                "pw",
                SmbDvrDelegate.resolveSmbPasswordSafely(storedCfg, "192.168.1.5", "dvr", "u", "", false, ""),
            )
            assertEquals(
                "",
                SmbDvrDelegate.resolveSmbPasswordSafely(storedCfg, "192.168.1.9", "dvr", "u", "", false, ""),
            )
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                http?.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun p0_06_p1_26_p2_11_uxControllerEnforcesGuardsOffMainFollowEvalTtfbAndPartialCancelReport(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-ux-remed-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("test-ux-main")
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("test-ux-io")
        val (defExec, defDisp) = newDaemonSingleThreadDispatcher("test-ux-default")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var mockHttp: OkHttpClient? = null
        var controller: UxPersonalizationAndDiagnosticsController? = null
        try {
            val fakeClockMs = AtomicLong(1_000L)
            val httpCalls = CopyOnWriteArrayList<String>()
            val capturedPolicies = CopyOnWriteArrayList<Pair<String, IptvHttpClient.OriginZonePolicy?>>()
            val rawMockHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                httpCalls.add("${req.method} ${req.url}")
                capturedPolicies.add("${req.method} ${req.url}" to req.tag(IptvHttpClient.OriginZonePolicy::class.java))
                if (req.method == "HEAD") {
                    fakeClockMs.addAndGet(15L) // Fast 15ms TTFB
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                } else {
                    fakeClockMs.addAndGet(500L) // 500ms body download
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ByteArray(128 * 1024).toResponseBody(null))
                        .build()
                }
            }.build().also { mockHttp = it }
            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            val ch = ChannelEntity(channelId = "ch-1", sourceId = "s1", streamRef = "https://example.invalid/live.ts", title = "Sports 1")
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                    allEnabledChannels = listOf(ch),
                    epgByChannelId = mapOf(
                        "ch-1" to listOf(
                            EpgProgramEntity(
                                sourceId = "s1",
                                tvgIdLower = "sp1",
                                startEpochSec = 10_000L,
                                endEpochSec = 14_000L,
                                title = "Big Match",
                            ),
                        ),
                    ),
                ),
            )
            val followScheduleThread = CopyOnWriteArrayList<String>()
            val diagSnapshot = java.util.concurrent.atomic.AtomicReference(
                com.dialbird.app.player.StreamDiagnosticsSnapshot.EMPTY.copy(
                    videoBitrateKbps = 4_500,
                    bufferedDurationMs = 2_000L,
                    frameRate = 60f,
                ),
            )
            val host = object : FakeUxHost() {
                override fun captureCurrentDiagnostics(slotIndex: Int) = diagSnapshot.get()

                override suspend fun scheduleFollowedProgrammeRecording(
                    channel: ChannelEntity,
                    title: String,
                    startEpochSec: Long,
                    endEpochSec: Long,
                ): Boolean {
                    followScheduleThread.add(Thread.currentThread().name)
                    return false
                }
            }
            val created = UxPersonalizationAndDiagnosticsController(
                parent = scope,
                ui = ui,
                prefs = prefs,
                dbProvider = { db },
                secretStore = secrets,
                tmdbSecretStore = FakeTmdbSecrets(),
                httpClient = IptvHttpClient(rawMockHttp),
                host = host,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                ioDispatcher = ioDisp,
                mainImmediate = mainDisp,
                nowMs = { 9_000_000L },
                elapsedMs = { fakeClockMs.get() },
                defaultDispatcher = defDisp,
            )
            controller = created

            // P0-06: Restricted/Kids/locked sessions cannot mutate UX/DoH/IntroDB/follow/speed test.
            ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false)) }
            created.setShowFormatBadges(false)
            created.setSubUseMargins(true)
            created.setSimpleTvMode(true)
            created.setRewindOnResumeSec(15)
            created.setWatchedThresholdPercent(80)
            created.setDohSettings(true, DohProvider.GOOGLE)
            created.setIntroDbEnabled(true)
            assertNull(created.toggleFollowProgramme("Big Match", channelId = "ch-1", autoRecord = true))
            created.runNetworkSpeedTest("https://speed.example.invalid/test").join()
            assertTrue(ui.value.showFormatBadges)
            assertFalse(ui.value.subUseMargins)
            assertFalse(ui.value.simpleTvMode)
            assertEquals(0, ui.value.rewindOnResumeSec)
            assertEquals(90, ui.value.watchedThresholdPercent)
            assertFalse(ui.value.dohEnabled)
            assertFalse(ui.value.introDbEnabled)
            assertTrue(httpCalls.isEmpty(), "speed test must not issue HTTP calls while restricted")

            // P0-06: Unlocking allows public speed test (with P2-11 HEAD TTFB latency != full download time)
            // while still rejecting arbitrary unconfigured private-LAN URLs!
            ui.update { it.copy(parent = ParentRules(enabled = false)) }
            created.runNetworkSpeedTest("http://192.168.1.1/admin", "Router").join()
            assertTrue(httpCalls.isEmpty(), "unconfigured private-LAN speed test must be rejected")
            assertNotNull(ui.value.speedTest.error)

            created.runNetworkSpeedTest("https://speed.example.invalid/1mb", "CDN").join()
            val spd = ui.value.speedTest.lastResult
            assertNotNull(spd)
            assertEquals(15L, spd.latencyMs, "latencyMs must report HEAD TTFB (15ms), not full download duration (500ms)")
            val publicPolicies = capturedPolicies.filter { it.first.contains("speed.example.invalid") }.map { it.second }
            assertEquals(2, publicPolicies.size)
            assertTrue(publicPolicies.all { it != null && !it.allowPrivateLan && !it.lanOnly && it.rootOriginHost == null })

            // P0-06: IPv6 bare SMB host and bracketed HDHR host must be recognized without truncating at ':',
            // attach pinned OriginZonePolicy(allowPrivateLan = true, lanOnly = true, rootOriginHost = parsedHost),
            // and still reject unconfigured sibling IPv6 LAN hosts!
            val hdhrSrc = PlaylistSourceEntity(
                id = "hdhr-v6",
                name = "HDHR IPv6",
                sourceType = SourceType.HDHOMERUN.name,
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            secrets.setSecrets("hdhr-v6", SourceSecrets(hdhomerunHost = "[fd00::2]:8080"))
            ui.update { cur ->
                cur.copy(
                    smbDvr = SmbDvrUiState(enabled = true, host = "fd00::1"),
                    sources = cur.sources + hdhrSrc,
                )
            }
            capturedPolicies.clear()
            httpCalls.clear()
            created.runNetworkSpeedTest("http://[fd00::3]:8080/speed", "Unconfigured IPv6").join()
            assertTrue(httpCalls.isEmpty(), "unconfigured sibling IPv6 LAN host must be rejected")
            assertNotNull(ui.value.speedTest.error)

            created.runNetworkSpeedTest("http://[fd00::1]:8080/speed", "SMB IPv6").join()
            val smbV6Policies = capturedPolicies.filter { it.first.contains("[fd00::1]") }.map { it.second }
            assertEquals(2, smbV6Policies.size, "configured bare IPv6 SMB host must issue HEAD + GET")
            assertTrue(
                smbV6Policies.all { it != null && it.allowPrivateLan && it.lanOnly && it.rootOriginHost == "fd00::1" },
                "configured LAN speed test must pin OriginZonePolicy to rootOriginHost=fd00::1: $smbV6Policies",
            )

            created.runNetworkSpeedTest("http://[fd00::2]:8080/speed", "HDHR IPv6").join()
            val hdhrV6Policies = capturedPolicies.filter { it.first.contains("[fd00::2]") }.map { it.second }
            assertEquals(2, hdhrV6Policies.size, "configured bracketed IPv6 HDHR host must issue HEAD + GET")
            assertTrue(
                hdhrV6Policies.all { it != null && it.allowPrivateLan && it.lanOnly && it.rootOriginHost == "fd00::2" },
                "configured LAN speed test must pin OriginZonePolicy to rootOriginHost=fd00::2: $hdhrV6Policies",
            )

            // P0-06: computeUnifiedContinueWatching fails closed on missing recording rows.
            val orphanProg = PlaybackProgressEntity(
                profileId = UserProfileEntity.DEFAULT_ID,
                itemKey = PlaybackProgressEntity.buildKey("recording", "rec-missing"),
                itemType = "recording",
                itemId = "rec-missing",
                title = "Hidden Recording",
                channelId = "ch-1",
                positionMs = 30_000L,
                durationMs = 100_000L,
                updatedAtEpochMs = 5_000L,
            )
            val cw = created.computeUnifiedContinueWatching(
                ui.value.copy(recordings = emptyList(), continueWatching = listOf(orphanProg)),
            )
            assertTrue(cw.isEmpty(), "orphaned recording progress must fail closed")

            // P1-26: evaluateFollowedProgrammesAsync must run off the Main thread.
            val rule = created.toggleFollowProgramme("Big Match", channelId = "ch-1", autoRecord = true)
            assertNotNull(rule)
            withTimeout(5_000) {
                while (ui.value.upcomingFollowedMatches.isEmpty()) delay(10)
            }
            assertTrue(followScheduleThread.isNotEmpty())
            assertTrue(
                followScheduleThread.none { it.startsWith("test-ux-main") },
                "follow evaluation must never run on Main thread: $followScheduleThread",
            )

            // P1-26: cancelChannelDiagnostics30s preserves partial report with completed == false.
            val diagJob = created.runChannelDiagnostics30s("ch-1", durationSec = 20, sampleIntervalMs = 10L)
            withTimeout(5_000) {
                while (created.channelDiagnostics30sFlow.value.samples.size < 2) delay(10)
            }
            created.cancelChannelDiagnostics30s()
            diagJob.join()
            val cancelledReport = created.channelDiagnostics30sFlow.value.report
            assertNotNull(cancelledReport, "cancelling after >=1 sample must publish partial diagnostics report")
            assertFalse(cancelledReport.completed, "cancelled diagnostics report must mark completed = false")
            assertTrue(cancelledReport.durationSec >= 2)

            // AND-03: Zero-sample idle playback must NEVER award 85/100.
            diagSnapshot.set(com.dialbird.app.player.StreamDiagnosticsSnapshot.EMPTY)
            created.runChannelDiagnostics30s("ch-1", durationSec = 2, sampleIntervalMs = 5L).join()
            assertEquals(null, created.channelDiagnostics30sFlow.value.report, "idle zero-sample check must not produce a score")
            assertNotNull(created.channelDiagnostics30sFlow.value.error, "idle zero-sample check must explain missing samples")
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mockHttp?.shutdownForTest()
                mainDisp.close()
                ioDisp.close()
                defDisp.close()
                mainExec.shutdownNow()
                ioExec.shutdownNow()
                defExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun l231_speedTestHandlesSingleReadUnder64KiBAndExcludesFirstReadTtfbFromMultiReadMbps(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-ux-l231-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("test-l231-main")
        val (ioExec, ioDisp) = newDaemonSingleThreadDispatcher("test-l231-io")
        val (defExec, defDisp) = newDaemonSingleThreadDispatcher("test-l231-default")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var mockHttp: OkHttpClient? = null
        var controller: UxPersonalizationAndDiagnosticsController? = null
        try {
            val fakeClockMs = AtomicLong(1_000L)
            val mode = AtomicInteger(0) // 0 = 32KiB single-read, 1 = 192KiB multi-read, 2 = 0B empty
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                if (req.method == "HEAD") {
                    fakeClockMs.addAndGet(15L)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(if (req.url.encodedPath.endsWith("/no-head")) 503 else 200)
                        .message("OK")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                } else {
                    when (mode.get()) {
                        0 -> {
                            fakeClockMs.addAndGet(20L)
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(ByteArray(32 * 1024).toResponseBody(null))
                                .build()
                        }
                        1 -> {
                            // 192 KiB streaming response (Okio reads 8 KiB segments): first read incurs 200ms TTFB;
                            // remaining 184 KiB complete over 100ms (188,416 B / 0.1s = 15.07 Mbps, excluding 200ms TTFB).
                            val totalBytes = 192L * 1024L
                            val streamingBody = object : okhttp3.ResponseBody() {
                                override fun contentType() = null
                                override fun contentLength() = totalBytes
                                override fun source(): okio.BufferedSource {
                                    var remaining = totalBytes
                                    val src = object : okio.Source {
                                        override fun read(sink: okio.Buffer, byteCount: Long): Long {
                                            if (remaining <= 0L) return -1L
                                            val toRead = minOf(byteCount, remaining)
                                            val isFirst = remaining == totalBytes
                                            val isLast = toRead == remaining
                                            if (isFirst) fakeClockMs.addAndGet(200L)
                                            if (isLast) fakeClockMs.addAndGet(100L)
                                            sink.write(ByteArray(toRead.toInt()))
                                            remaining -= toRead
                                            return toRead
                                        }
                                        override fun timeout() = okio.Timeout.NONE
                                        override fun close() = Unit
                                    }
                                    return src.buffer()
                                }
                            }
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(streamingBody)
                                .build()
                        }
                        else -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(ByteArray(0).toResponseBody(null))
                                .build()
                        }
                    }
                }
            }.build().also { mockHttp = it }
            val ui = FakeUi()
            val created = UxPersonalizationAndDiagnosticsController(
                parent = scope,
                ui = ui,
                prefs = InMemoryPreferencesStore(),
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                tmdbSecretStore = FakeTmdbSecrets(),
                httpClient = IptvHttpClient(client),
                host = FakeUxHost(),
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                ioDispatcher = ioDisp,
                mainImmediate = mainDisp,
                nowMs = { 9_000_000L },
                elapsedMs = { fakeClockMs.get() },
                defaultDispatcher = defDisp,
            )
            controller = created

            // 1. Single-read response <= 64 KiB (32 KiB over 20ms = 13.11 Mbps) must succeed instead of throwing.
            mode.set(0)
            created.runNetworkSpeedTest("https://speed.example.invalid/32k", "Small").join()
            val small = ui.value.speedTest.lastResult
            assertNull(ui.value.speedTest.error)
            assertNotNull(small)
            assertEquals(15L, small.latencyMs)
            assertTrue(kotlin.math.abs(13.11 - small.downloadMbps) < 0.01, "Expected ~13.11 Mbps, got ${small.downloadMbps}")

            // 2. Multi-read response (192 KiB): excludes first 8 KiB segment & 200ms TTFB -> 184 KiB / 100ms = 15.07 Mbps.
            mode.set(1)
            created.runNetworkSpeedTest("https://speed.example.invalid/192k", "Large").join()
            val large = ui.value.speedTest.lastResult
            assertNull(ui.value.speedTest.error)
            assertNotNull(large)
            assertEquals(15L, large.latencyMs)
            assertTrue(kotlin.math.abs(15.07 - large.downloadMbps) < 0.02, "Expected ~15.07 Mbps, got ${large.downloadMbps}")

            // A failed HEAD uses the successful GET's first byte, not its 100 ms transfer time.
            created.runNetworkSpeedTest("https://speed.example.invalid/no-head", "Fallback").join()
            assertNull(ui.value.speedTest.error)
            val fallback = assertNotNull(ui.value.speedTest.lastResult)
            assertEquals(200L, fallback.latencyMs)
            assertEquals(large.downloadMbps, fallback.downloadMbps)

            // 3. Empty 0-byte body must still fail cleanly.
            mode.set(2)
            created.runNetworkSpeedTest("https://speed.example.invalid/empty", "Empty").join()
            assertNotNull(ui.value.speedTest.error)
        } finally {
            try {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
                )
            } finally {
                mockHttp?.shutdownForTest()
                mainDisp.close()
                ioDisp.close()
                defDisp.close()
                mainExec.shutdownNow()
                ioExec.shutdownNow()
                defExec.shutdownNow()
                dir.deleteRecursively()
            }
        }
    }
}
