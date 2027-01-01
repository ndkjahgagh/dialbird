package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaStream
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.store.JellyfinLiveServer
import com.dialbird.app.store.JellyfinLiveTuner
import com.dialbird.app.store.JellyfinTunerBusyException
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmVodDownloadPlatformHost
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.dvr.AutoDvrDelegate
import com.dialbird.app.vm.dvr.DispatcharrDvrDelegate
import com.dialbird.app.vm.dvr.DvrSharedContext
import com.dialbird.app.vm.localmedia.LocalMediaController
import com.dialbird.app.vm.plex.PlexEndpointRouter
import com.dialbird.app.vm.plex.PlexOfflineAlternateAvailableException
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.IOException
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent Round-2 `core-vm` probe regression suite converting all 5 `v90-probes/core-vm` probes
 * probes (`RecheckAlternateResume`, `RecheckBooking`, `RecheckPipIdentity`, `RecheckStore`,
 * `RecheckTunerFailure`) plus T05, D06, D07, G03, S01, and Live Dispatcharr logo failure
 * diagnostics into asserting tests using only allowlisted test domains.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Round2CoreVmRemediationTest {

    // ==================== 1. P01 (Converted from RecheckAlternateResume.kt) ====================

    @Test
    fun p01_acceptingOfflineAlternateOpensAtAlternatesOwnResumeNotOriginalViewOffset() {
        val base = "http://192.168.1.50:32400"
        val config = PlexConfig(
            enabled = true,
            accountToken = "tok-123",
            clientIdentifier = "cid",
            serverName = "Home",
            serverMachineId = "m1",
            serverAccessToken = "srv-tok",
            lanBaseUrls = listOf(base),
        )
        val twoVersions = PlexMediaItem(
            ratingKey = "42",
            key = "/library/metadata/42",
            type = "movie",
            title = "Director Edition Film",
            durationMs = 6_600_000L,
            viewOffsetMs = 900_000L,
            media = listOf(
                PlexMediaVersion(
                    id = 1L,
                    container = "mp4",
                    parts = listOf(PlexMediaPart(id = 1L, key = "/library/parts/1/file.mp4", container = "mp4")),
                ),
                PlexMediaVersion(
                    id = 2L,
                    container = "mp4",
                    parts = listOf(PlexMediaPart(id = 2L, key = "/library/parts/2/file.mp4", container = "mp4")),
                ),
            ),
        )
        val dir = Files.createTempDirectory("dialbird-r2-p01-").toFile()
        val http = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder()
            .addInterceptor { chain ->
                val onServer = chain.request().url.host == "192.168.1.50"
                val path = chain.request().url.encodedPath
                val body = when {
                    path == "/identity" -> """{"MediaContainer":{"machineIdentifier":"m1","version":"1.41.0"}}"""
                    path.startsWith("/library/parts/") -> "PAYLOAD"
                    else -> """{"MediaContainer":{}}"""
                }
                val type = if (body == "PAYLOAD") "video/mp4" else "application/json"
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (onServer) 200 else 404)
                    .message("OK")
                    .header("Content-Length", body.length.toString())
                    .body(body.toResponseBody(type.toMediaType()))
                    .build()
            }.build()
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(http),
                vodDownloadPlatform = JvmVodDownloadPlatformHost(dir.absolutePath),
            ) { store, db, engine, _, _, _ ->
                store.uiStateAccess.update {
                    it.copy(
                        enabledModules = EnabledAppModules(iptvLive = true, plex = true),
                        modulesConfigured = true,
                        rewindOnResumeSec = 0,
                    )
                }
                store.plexController.initializeFromStore()
                assertTrue(store.uiState.value.plex.isConfigured)
                assertNotNull(store.plexController.currentEndpoint)

                val firstFile = dir.resolve("first.mp4").apply { writeText("first-version-payload") }
                db.vodDownloadDao().upsert(
                    VodDownloadEntity(
                        downloadId = "dl-part-1",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        sourceId = "plex",
                        itemKind = "plex_movie",
                        itemId = "42",
                        title = "Director Edition Film",
                        streamRef = "$base/library/parts/1/file.mp4",
                        localPath = firstFile.absolutePath,
                        downloadMode = PlexDownloadMode.ORIGINAL.name,
                        plexServerMachineId = "m1",
                        status = VodDownloadEntity.STATUS_COMPLETED,
                        updatedAtEpochMs = 10L,
                    ),
                )
                db.playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        itemKey = PlaybackProgressEntity.buildKey("offline_vod", "dl-part-1"),
                        itemType = "offline_vod",
                        itemId = "dl-part-1",
                        title = "Offline",
                        positionMs = 123_000L,
                        durationMs = 6_600_000L,
                        updatedAtEpochMs = 20L,
                        profileId = UserProfileEntity.DEFAULT_ID,
                    ),
                )

                val controller = store.plexController
                assertTrue(controller.selectPlaybackPart(twoVersions, 2L))
                assertEquals(2L, controller.selectedPartIdFor("42"))

                val router = controller.javaClass.getDeclaredField("endpointRouter")
                    .apply { isAccessible = true }
                    .get(controller) as PlexEndpointRouter
                assertTrue(router.invalidateEndpointIfMatches(assertNotNull(controller.currentEndpoint).baseUrl))
                assertNull(controller.currentEndpoint)

                val ex = assertFailsWith<PlexOfflineAlternateAvailableException> {
                    controller.planPlayback(
                        item = twoVersions,
                        part = twoVersions.primaryPart,
                        modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                        registerActiveSession = false,
                    )
                }
                assertEquals("dl-part-1", ex.prompt.downloadedDownloadId)
                assertEquals(2L, ex.prompt.requestedPartId)
                assertEquals(123_000L, ex.prompt.downloadedResumePositionMs)
                assertEquals(2L, controller.selectedPartIdFor("42"))

                store.openPlexPlayback(
                    item = twoVersions,
                    modeOverride = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                )
                assertTrue(awaitCondition { store.uiState.value.pendingPlexOfflineAlternatePrompt != null })
                val prompt = assertNotNull(store.uiState.value.pendingPlexOfflineAlternatePrompt)
                assertEquals("dl-part-1", prompt.downloadedDownloadId)
                assertEquals(123_000L, prompt.downloadedResumePositionMs)
                assertEquals(0, engine.openCalls.size)

                store.confirmPlayPlexOfflineAlternate()
                assertTrue(awaitCondition { engine.openCalls.isNotEmpty() })
                assertNull(store.uiState.value.pendingPlexOfflineAlternatePrompt)
                val opened = engine.openCalls.last()
                assertTrue(opened.request.url.endsWith("first.mp4"), "Expected first.mp4, got ${opened.request.url}")
                assertEquals(
                    123_000L,
                    opened.config.startPositionMs,
                    "Confirmed alternate offline file must open at the alternate copy's own resume position (123_000L)",
                )
                assertNotEquals(
                    900_000L,
                    opened.config.startPositionMs,
                    "Must NEVER open alternate download at the unplayed original version's viewOffsetMs (900_000L)",
                )
                assertEquals(2L, controller.selectedPartIdFor("42"), "Explicit version pin must stay on part 2")

                // C-M4: Closing single player must persist final closingPosMs to the alternate download's progress slot.
                engine.slotPositions[0] = 456_000L
                engine.slotConfirmedPositions[0] = 456_000L
                store.closeSinglePlayer()
                assertTrue(
                    awaitCondition {
                        db.playbackProgressDao()
                            .getByKey(PlaybackProgressEntity.buildKey("offline_vod", "dl-part-1"), UserProfileEntity.DEFAULT_ID)
                            ?.positionMs == 456_000L
                    },
                    "closeSinglePlayer must persist final closingPosMs to offline_vod:dl-part-1 before clearing activePlexOfflineDownloadId",
                )
            }
        } finally {
            http.shutdownForTest()
            dir.deleteRecursively()
        }
    }

    // ==================== 2. D01 (Converted from RecheckBooking.kt) ====================

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class StubDvrHost : DvrHost {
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
    }

    private open class RecordingStubDvrPlatform : DvrPlatform {
        val autoScheduled = CopyOnWriteArrayList<Recording>()
        val retimedIds = CopyOnWriteArrayList<String>()
        var handleRetimeInPlatform: Boolean = true
        override fun putDvrPadding(pre: Int, post: Int) = Unit
        override fun putCommercialSkipMode(mode: CommercialSkipMode) = Unit
        override fun putCommercialJumpSec(sec: Int) = Unit
        override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int) = item
        override suspend fun scheduleAutoDvrRecording(
            item: Recording,
            prePaddingMinutes: Int,
            postPaddingMinutes: Int,
            trims: List<ScheduledWindowTrim>,
        ) {
            autoScheduled.add(item)
        }
        override suspend fun retimeAutoDvrRecording(
            recordingId: String,
            newStartMs: Long,
            newEndMs: Long,
            newTitle: String,
            programUid: String,
        ): Boolean {
            retimedIds.add(recordingId)
            return handleRetimeInPlatform
        }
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

    private class StubSmbSecrets : SmbDvrSecretStore {
        private var cfg = SmbDvrConfig()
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

    @Test
    fun d01_editedDispatcharrSourceQuarantinesPendingBookingAndNeverPostsToSecondHost() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-d01-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val posts = CopyOnWriteArrayList<String>()
        val postCount = AtomicInteger(0)
        val capturedReqId = AtomicReference("")
        val mode = AtomicReference("TIMEOUT_AFTER_CREATE")
        val recordingsJson = AtomicReference("[]")
        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                fun resp(code: Int, body: String) = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error")
                    .body(body.toResponseBody(null))
                    .build()
                when {
                    path.endsWith("/api/accounts/users/me/") ->
                        resp(200, """{"user_level":10,"custom_properties":{"dvr_access":"manage"}}""")
                    path.endsWith("/api/channels/channels/") ->
                        resp(200, """[{"id":42,"uuid":"u-42","channel_number":"42","name":"Arena","tvg_id":"arena.1"}]""")
                    req.method == "GET" && path.endsWith("/api/channels/recordings/") ->
                        resp(200, recordingsJson.get())
                    req.method == "POST" && path.endsWith("/api/channels/recordings/") -> {
                        postCount.incrementAndGet()
                        posts.add(req.url.host)
                        val buf = Buffer()
                        req.body?.writeTo(buf)
                        val bodyStr = buf.readUtf8()
                        Regex(""""dialbird_request_id"\s*:\s*"([^"]+)"""").find(bodyStr)?.groupValues?.get(1)?.let {
                            capturedReqId.set(it)
                        }
                        when (mode.get()) {
                            "TIMEOUT_AFTER_CREATE" -> throw IOException("Read timed out")
                            else -> resp(201, """{"id":99,"channel":42,"title":"Show"}""")
                        }
                    }
                    else -> resp(404, "{}")
                }
            }
            .build()
        try {
            val nowMs = 1_796_500_000_000L
            val startMs = nowMs + 600_000L
            val endMs = nowMs + 4_200_000L
            val src = PlaylistSourceEntity(
                id = "disp-1",
                name = "Dispatcharr",
                sourceType = SourceType.DISPATCHARR.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-disp-42",
                sourceId = "disp-1",
                streamRef = "https://a.example.com/proxy/ts/stream/u-42",
                tvgId = "arena.1",
                tvgIdLower = "arena.1",
                title = "Arena",
                bucket = "Sports",
            )
            db.playlistSourceDao().upsert(src)
            val secrets = InMemorySecretStore().apply {
                setSecrets(
                    "disp-1",
                    SourceSecrets(
                        dispatcharrUrl = "https://a.example.com",
                        dispatcharrApiToken = "tok-valid",
                    ),
                )
            }
            val ui = FakeUi(MainUiState(sources = listOf(src), allEnabledChannels = listOf(ch), visibleChannels = listOf(ch)))
            fun buildDelegate() = DispatcharrDvrDelegate(
                DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = RecordingStubDvrPlatform(),
                    secretStore = StubSmbSecrets(),
                    dbProvider = { db },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = mainDisp),
                    strings = StubStrings,
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = mainDisp,
                    nowMs = { nowMs },
                    sourceSecretProvider = secrets,
                    dispatcharrDvrClient = DispatcharrDvrClient(IptvHttpClient(okClient)),
                ),
            )

            val delegate1 = buildDelegate()
            val err1 = delegate1.scheduleDispatcharrRecording(ch, "Finals Game", startMs, endMs, 0, 0)
            assertNotNull(err1)
            assertEquals(listOf("a.example.com"), posts.toList())
            val reqId = capturedReqId.get()
            assertTrue(reqId.startsWith("db_disp-1_42_"))
            val persisted = assertNotNull(db.dispatcharrPendingBookingDao().getByRequestId(reqId))
            assertEquals(DispatcharrPendingBookingEntity.STATUS_CHECKING, persisted.status)
            assertEquals(
                DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com"),
                persisted.destinationBindingKey,
            )

            // Edit the existing source in place to a second Dispatcharr server.
            secrets.setSecrets(
                "disp-1",
                SourceSecrets(
                    dispatcharrUrl = "https://b.example.com",
                    dispatcharrApiToken = "tok-second",
                ),
            )
            mode.set("SUCCESS")
            recordingsJson.set("[]")

            val delegate2 = buildDelegate()
            delegate2.reconcilePendingBookings("disp-1")

            val afterReconcile = assertNotNull(db.dispatcharrPendingBookingDao().getByRequestId(reqId))
            assertEquals(
                DispatcharrPendingBookingEntity.STATUS_QUARANTINED,
                afterReconcile.status,
                "Edited source origin must quarantine pending booking instead of replaying against b.example.com",
            )
            assertEquals(listOf("a.example.com"), posts.toList(), "Reconcile must NEVER POST to b.example.com")

            val retryErr = delegate2.retryPendingBooking(reqId)
            assertNotNull(retryErr, "Retry on quarantined booking must fail with quarantine error")
            assertEquals(listOf("a.example.com"), posts.toList(), "Retry must NEVER POST to b.example.com")
            assertEquals(1, postCount.get())
        } finally {
            try {
                closeDatabaseAfterWork(scope = parent, db = db)
            } finally {
                okClient.shutdownForTest()
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    // ==================== 3. U02 (Converted from RecheckPipIdentity.kt) ====================

    private class PipFakeSlot0Handle : PlayerSlotHandle {
        val pauses = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
        override fun play() = Unit
        override fun pause() { pauses.incrementAndGet() }
        override fun seekTo(positionMs: Long) = Unit
        override fun stop() { stopCalls.incrementAndGet() }
        override fun stop(clearItems: Boolean) { stopCalls.incrementAndGet() }
        override fun setVolume(volume: Float) = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = error("unused")
        override fun currentPositionMs(): Long = 45_000L
        override fun durationMs(): Long = 3_600_000L
    }

    private class PipFakeSlot0Engine : PlaybackEngine {
        val slot0 = PipFakeSlot0Handle()
        private val _slots = MutableStateFlow(
            mapOf(
                0 to PlayerSlotState(
                    slotId = 0,
                    status = SlotPlaybackStatus.READY,
                    playWhenReady = true,
                    isPlaying = true,
                ),
            ),
        )
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = slot0
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    @Test
    fun u02_savedRecordingPipUsesOpaqueHostTokenAndIgnoresStaleOrUnrelatedCounter() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-r2-u02-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-u02-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) {
                putBoolean("onboarding_completed", true)
                putBoolean("bg_audio_enabled", false)
            }
        }
        val engine = PipFakeSlot0Engine()
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = engine,
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                store.setSavedRecordingOpen(true)
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        isTvDevice = false,
                        bgAudioEnabled = false,
                        enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                        parent = ParentRules(enabled = false, unlocked = false),
                        cast = CastSessionUiState(connectionState = CastConnectionState.DISCONNECTED),
                        singlePlayer = cur.singlePlayer.copy(
                            isSinglePlayerOpen = false,
                            isPaused = false,
                            isLiveStream = false,
                        ),
                    )
                }

                // Close and reopen saved recording to simulate second playback on a fresh native slot.
                store.setSavedRecordingOpen(false)
                val owner = store.beginSavedRecordingPipSession()
                assertEquals(owner, store.currentSavedRecordingPipToken())
                assertEquals(owner, store.hostLifecycle.pipPlaybackGeneration)
                assertTrue(owner > 1L, "Second saved-recording session must have opaque token > 1L, got $owner")

                store.onBackgroundStop(keepLiveAudioAlive = false, keepPictureInPicture = true)
                assertTrue(store.hostLifecycle.savedRecordingPipActive)
                assertEquals(0, store.hostLifecycle.backgroundPipEndedRevision.value)

                // Unrelated/stale native slot open counter (1L), zero, and null wildcard must be ignored (C-M19).
                store.onPictureInPictureStoppedWhileBackgrounded(1L)
                store.onPictureInPictureStoppedWhileBackgrounded(0L)
                store.onPictureInPictureStoppedWhileBackgrounded(null)
                assertEquals(0, engine.slot0.pauses.get(), "Stale/unrelated counter 1L, 0L, or null wildcard must be ignored")
                assertTrue(store.hostLifecycle.savedRecordingPipActive, "PiP must remain active on mismatched/wildcard token")
                assertEquals(0, store.hostLifecycle.backgroundPipEndedRevision.value)

                // Exact opaque host token fires pause once and increments backgroundPipEndedRevision.
                store.onPictureInPictureStoppedWhileBackgrounded(owner)
                assertEquals(1, engine.slot0.pauses.get(), "Exact host token must pause saved recording once")
                assertFalse(store.hostLifecycle.savedRecordingPipActive)
                assertEquals(1, store.hostLifecycle.backgroundPipEndedRevision.value)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    // ==================== 4. S04 + G02 + S01 + Logo Diagnostics (Converted from RecheckStore.kt) ====================

    @Test
    fun s04_g02_scopedOutboxIncludesProfilePlexAndJellyfinAndExcludesOtherProfiles_andCopyChooserLinksExternalIdsAndLocal() =
        runBlocking {
            val tmpDir = Files.createTempDirectory("dialbird-r2-s04-g02-").toFile()
            val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
            val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-s04-g02-main")
            val scope = CoroutineScope(SupervisorJob() + mainDisp)
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("bg_audio_enabled", false)
                }
            }
            val fakeLocalFs = object : LocalMediaPlatformFs {
                override val deviceId: String = "r2-dev-1"
                override suspend fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult =
                    LocalRootProbeResult(LocalPermissionStatus.GRANTED, volumeId = "vol-1", displayName = "Local Films")
                override suspend fun enumerateDirectoryBatches(
                    platformAccessRef: String,
                    batchSize: Int,
                    onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
                ) = Unit
                override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? = null
                override suspend fun computeLightweightFingerprint(
                    platformAccessRef: String,
                    relativePath: String,
                    providerFileId: String,
                    sizeBytes: Long,
                ): String = "fp:$relativePath"
                override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String =
                    "file:///local/${asset.relativePath}"
            }
            val fakeLocalPlatform = object : LocalMediaPlatform {
                override val platformFs: LocalMediaPlatformFs = fakeLocalFs
                override val supportsFolderPicker: Boolean = true
                override val supportsSingleFilePicker: Boolean = true
            }
            val engine = PipFakeSlot0Engine()
            val secretStore = com.dialbird.app.vm.core.InMemorySecretStore().apply {
                setPlexConfig(
                    PlexConfig(
                        enabled = true,
                        accountToken = "tok-px",
                        clientIdentifier = "cid-px",
                        serverName = "PX",
                        serverMachineId = "px",
                        serverAccessToken = "srv-tok",
                        ownerUserUuid = "u",
                        activeHomeUserUuid = "u",
                        verifiedSingleUnprotectedOwnerUuid = "u",
                        lanBaseUrls = listOf("https://px.example.com"),
                    ),
                )
                setJellyfinConfig(
                    JellyfinConfig(
                        enabled = true,
                        serverUrl = "https://jf.example.com",
                        serverId = "S",
                        userId = "u",
                        accessToken = "jf-tok",
                        deviceId = "dev-jf",
                    ),
                )
            }
            Dispatchers.setMain(mainDisp)
            val store = DialbirdStore(
                parentScope = scope,
                prefs = prefs,
                secretStore = secretStore,
                dbProvider = { db },
                playbackEngine = engine,
                localMediaPlatform = fakeLocalPlatform,
                autoStartStartupLoads = false,
                mainImmediate = mainDisp,
                ioDispatcher = Dispatchers.IO,
                defaultDispatcher = Dispatchers.Default,
            )
            try {
                withContext(mainDisp) {
                    store.onForegroundStart()
                    store.uiStateHolder.update {
                        it.copy(enabledModules = EnabledAppModules(iptvLive = true, localMedia = true, plex = true, jellyfin = true))
                    }

                    // --- S04: Profile- and server-scoped Plex + Jellyfin outbox ---
                    val dao = db.plexOfflineProgressOutboxDao()
                    val owner = store.uiStateHolder.value.activeProfile.id
                    val jfServerKey = PlexOfflineOutboxSyncer.jellyfinServerId("https://jf.example.com", "S")
                    val ownPlex = PlexOfflineProgressOutboxEntity(
                        profileId = owner,
                        plexUserUuid = "u",
                        serverMachineId = "px",
                        ratingKey = "first",
                        positionMs = 10_000L,
                        durationMs = 1_500_000L,
                        updatedAtEpochMs = 10_000L,
                        syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                        conflictRemotePositionMs = 30_000L,
                    )
                    val otherProfile = ownPlex.copy(
                        profileId = "other",
                        plexUserUuid = "other-user",
                        ratingKey = "different-profile",
                    )
                    val ownJf = ownPlex.copy(
                        serverMachineId = jfServerKey,
                        ratingKey = "jellyfin",
                    )
                    val sameProfileWrongUser = ownPlex.copy(
                        plexUserUuid = "other-user",
                        ratingKey = "wrong-user",
                    )
                    dao.upsert(ownPlex)
                    dao.upsert(otherProfile)
                    dao.upsert(ownJf)
                    dao.upsert(sameProfileWrongUser)

                    val pxItem = PlexMediaItem(
                        ratingKey = "900",
                        key = "/library/metadata/900",
                        guid = "imdb://tt2543164",
                        type = "movie",
                        title = "Same Film",
                        durationMs = 7_200_000L,
                        viewOffsetMs = 1_200_000L,
                        librarySectionTitle = "Movies",
                    )
                    val jfItemWithIds = JellyfinItem(
                        id = "other-key",
                        name = "Same Film",
                        type = "Movie",
                        runTimeTicks = 72_000_000_000L,
                        playbackPositionTicks = 6_000_000_000L,
                        libraryViewName = "Movies",
                        providerIds = mapOf("Imdb" to "tt2543164"),
                    )
                    store.uiStateHolder.update {
                        it.copy(
                            plex = PlexUiState(
                                isConfigured = true,
                                serverMachineId = "px",
                                activeHomeUserUuid = "u",
                                activeBaseUrl = "https://px.example.com",
                                hubs = listOf(
                                    PlexHub(
                                        hubIdentifier = "continueWatching",
                                        title = "Continue Watching",
                                        items = listOf(pxItem),
                                    ),
                                ),
                            ),
                            jellyfin = JellyfinUiState(
                                isConfigured = true,
                                serverUrl = "https://jf.example.com",
                                serverId = "S",
                                userId = "u",
                                resumeItems = listOf(jfItemWithIds),
                            ),
                        )
                    }

                    val outboxStatus = store.refreshOutboxSyncStatus()
                    assertEquals(2, outboxStatus.conflictCount)
                    assertEquals(
                        listOf("first", "jellyfin"),
                        outboxStatus.conflicts.map { it.ratingKey }.sorted(),
                        "Scoped outbox must include active profile Plex + Jellyfin and exclude other profiles",
                    )
                    assertFalse(
                        store.resolveOutboxConflictUseLocal(otherProfile),
                        "Outbox resolution must reject another profile's row",
                    )
                    assertTrue(
                        store.resolveOutboxConflictUseLocal(ownJf),
                        "Outbox resolution must authorize and dispatch active profile Jellyfin row",
                    )
                    assertEquals(
                        PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING,
                        dao.getByKey(owner, "u", jfServerKey, "jellyfin")?.syncState,
                    )

                    // LOW-26: Signing out Jellyfin in secretStore must exclude Jellyfin outbox rows even if UI state is stale.
                    secretStore.clearJellyfinConfig()
                    val signedOutJfStatus = store.refreshOutboxSyncStatus()
                    assertEquals(
                        listOf("first"),
                        signedOutJfStatus.conflicts.map { it.ratingKey },
                        "Stale UI Jellyfin state must NOT authorize outbox rows after secretStore clears credentials",
                    )
                    secretStore.setJellyfinConfig(
                        JellyfinConfig(
                            enabled = true,
                            serverUrl = "https://jf.example.com",
                            serverId = "S",
                            userId = "u",
                            accessToken = "jf-tok",
                            deviceId = "dev-jf",
                        ),
                    )

                    // --- G02: Auto-group Plex guid + Jellyfin providerIds + Local externalIds ---
                    db.localMediaDao().upsertRoot(
                        LocalMediaRootEntity(
                            rootId = "root-1",
                            deviceId = "r2-dev-1",
                            platformAccessRef = "file:///local",
                            displayName = "Local Films",
                            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                        ),
                    )
                    db.localMediaDao().upsertAssets(
                        listOf(
                            LocalMediaAssetEntity(
                                assetId = "asset-1",
                                rootId = "root-1",
                                relativePath = "Same Film (2016) {imdb-tt2543164}.mkv",
                                fileName = "Same Film (2016) {imdb-tt2543164}.mkv",
                                sizeBytes = 1024L,
                            ),
                        ),
                    )
                    db.localMediaDao().upsertEditions(
                        listOf(
                            LocalMediaEditionEntity(
                                editionId = "ed-1",
                                rootId = "root-1",
                                title = "Same Film",
                                durationMs = 7_200_000L,
                                orderedPartAssetIdsJson = """["asset-1"]""",
                                externalIdsJson = """{"imdb":"tt2543164"}""",
                            ),
                        ),
                    )

                    val linkedGroups = store.refreshUnifiedWorkCopyGroups()
                    assertEquals(1, linkedGroups.size, "Matching imdb ID across Plex, Jellyfin, and Local must auto-group into 1 group")
                    val linkedKinds = linkedGroups.single().copies.map { it.sourceKind }.toSet()
                    assertEquals(
                        setOf(WorkCopySourceKind.PLEX, WorkCopySourceKind.JELLYFIN, WorkCopySourceKind.LOCAL_FILE),
                        linkedKinds,
                    )
                    assertTrue(linkedGroups.single().copies.all { it.externalIds["imdb"] == "tt2543164" })

                    // --- G02: Manual groupWorkCopies & ungroupWorkCopy when Jellyfin lacks providerIds ---
                    db.localMediaDao().deleteRootById("root-1")
                    store.localMediaController.refresh(owner)
                    store.uiStateHolder.update {
                        it.copy(
                            localMedia = store.localMediaController.state.value,
                            jellyfin = it.jellyfin.copy(
                                resumeItems = listOf(jfItemWithIds.copy(providerIds = emptyMap())),
                            ),
                        )
                    }
                    val unlinkedGroups = store.refreshUnifiedWorkCopyGroups()
                    val unlinkedCopies = unlinkedGroups.flatMap { it.copies }
                    assertEquals(2, unlinkedCopies.size)
                    assertEquals(2, unlinkedGroups.size, "Unverified title-only match without shared IDs must remain separate")

                    store.groupWorkCopies(unlinkedCopies.map { it.copyKey }, "two")
                    assertEquals(
                        listOf(2),
                        store.uiState.value.unifiedWorkCopyGroups.map { it.copies.size },
                        "groupWorkCopies must immediately refresh uiState into 1 merged group",
                    )
                    val jfCopyKey = unlinkedCopies.first { it.sourceKind == WorkCopySourceKind.JELLYFIN }.copyKey
                    store.ungroupWorkCopy(jfCopyKey)
                    assertEquals(
                        listOf(1, 1),
                        store.uiState.value.unifiedWorkCopyGroups.map { it.copies.size }.sorted(),
                        "ungroupWorkCopy must immediately split back into 2 groups",
                    )

                    // --- G02: Signed-out Local Media edition projected before first resume + owner-change invalidation ---
                    db.localMediaDao().upsertRoot(
                        LocalMediaRootEntity(
                            rootId = "root-signed-out",
                            deviceId = "r2-dev-1",
                            platformAccessRef = "file:///local",
                            displayName = "Signed Out USB",
                            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                        ),
                    )
                    db.localMediaDao().upsertAssets(
                        listOf(
                            LocalMediaAssetEntity(
                                assetId = "asset-so-1",
                                rootId = "root-signed-out",
                                relativePath = "Solo Documentary.mkv",
                                fileName = "Solo Documentary.mkv",
                                sizeBytes = 2048L,
                            ),
                        ),
                    )
                    db.localMediaDao().upsertEditions(
                        listOf(
                            LocalMediaEditionEntity(
                                editionId = "ed-so-1",
                                rootId = "root-signed-out",
                                title = "Solo Documentary",
                                durationMs = 5_400_000L,
                                orderedPartAssetIdsJson = """["asset-so-1"]""",
                            ),
                        ),
                    )
                    store.uiStateHolder.update {
                        it.copy(
                            plex = PlexUiState(),
                            jellyfin = JellyfinUiState(),
                            unifiedContinueWatching = emptyList(),
                            continueWatching = emptyList(),
                            localMedia = it.localMedia.copy(editions = emptyList()),
                        )
                    }
                    val signedOutGroups = store.refreshUnifiedWorkCopyGroups()
                    assertEquals(1, signedOutGroups.size, "Signed-out local edition must project before first resume")
                    assertEquals(WorkCopySourceKind.LOCAL_FILE, signedOutGroups.single().primaryCopy.sourceKind)
                    assertEquals(0L, signedOutGroups.single().primaryCopy.resumePositionMs)

                    // LOW-27: Disabling localMedia hides local editions even when non-empty editions are passed in.
                    val fakeLocal = com.dialbird.app.localmedia.LocalMediaEditionWithDetails(
                        root = LocalMediaRootEntity(
                            rootId = "r-disabled",
                            deviceId = "d1",
                            platformAccessRef = "file:///local",
                            displayName = "Local",
                            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                        ),
                        edition = LocalMediaEditionEntity(
                            editionId = "ed-disabled",
                            rootId = "r-disabled",
                            title = "Hidden When Disabled",
                            durationMs = 3_600_000L,
                        ),
                        parts = emptyList(),
                        tracks = emptyList(),
                        progress = null,
                    )
                    val disabledLocalState = store.uiState.value.copy(
                        enabledModules = store.uiState.value.enabledModules.copy(localMedia = false),
                    )
                    assertTrue(
                        store.uxPersonalization.computeUnifiedWorkCopyGroups(
                            state = disabledLocalState,
                            localEditions = listOf(fakeLocal),
                        ).isEmpty(),
                        "LOW-27: Local editions must not project when enabledModules.localMedia=false",
                    )

                    // Owner change via uiStateAccess synchronously clears stale work copy groups.
                    store.uiStateAccess.update {
                        it.copy(activeProfile = UserProfileEntity(id = "prof-2", name = "Guest"))
                    }
                    assertTrue(
                        store.uiState.value.unifiedWorkCopyGroups.isEmpty(),
                        "Owner change must immediately clear stale unifiedWorkCopyGroups",
                    )

                    // --- S01: canKeepRecoverableWatchlist distinguishes unreadable base vs recoverable base ---
                    prefs.edit(commit = true) {
                        putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, "{not-valid-json")
                        remove(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON + "_edits")
                    }
                    val unreadableHealth = store.refreshPersonalizationHealth()
                    assertTrue(unreadableHealth.watchlistDamaged)
                    assertFalse(
                        unreadableHealth.canKeepRecoverableWatchlist,
                        "UNREADABLE_BASE must disable Keep recoverable items",
                    )
                    assertFalse(unreadableHealth.canKeepRecoverableBase)

                    // Repair damaged store before seeding a valid base + corrupt delta journal.
                    store.repairPersonalizationStore(
                        watchlist = true,
                        followed = false,
                        keepRecoverableBase = false,
                    )
                    UxPreferencesStore.replaceVodWatchlistAll(
                        prefs,
                        listOf(
                            VodWatchlistItem(
                                profileId = owner,
                                itemKey = "movie:src-1:m1",
                                itemKind = "movie",
                                itemId = "m1",
                                sourceId = "src-1",
                                title = "Recoverable Film",
                            ),
                        ),
                    )
                    // Corrupt only the delta journal while leaving the base readable.
                    prefs.edit(commit = true) {
                        putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON + "_edits", "{corrupt-delta")
                    }
                    val recoverableHealth = store.refreshPersonalizationHealth()
                    assertTrue(recoverableHealth.watchlistDamaged)
                    assertEquals(1, recoverableHealth.watchlistRecoverableCount)
                    assertTrue(recoverableHealth.canKeepRecoverableWatchlist)
                    assertTrue(recoverableHealth.canKeepRecoverableBase)

                    // --- Live Dispatcharr Logo Failure Diagnostics: session-deduplicated counter ---
                    store.onChannelLogoLoadFailed(channelId = "ch-1", sourceId = "src-disp")
                    store.onChannelLogoLoadFailed(channelId = "ch-1", sourceId = "src-disp")
                    store.recordChannelLogoLoadFailure(sourceId = "src-disp", channelId = "ch-1")
                    store.onChannelLogoLoadFailed(channelId = "ch-2", sourceId = "src-disp")
                    assertEquals(2, store.sessionLogoLoadFailureCount("src-disp"))
                    assertEquals(
                        2,
                        store.uiState.value.guideHealthBySource["src-disp"]?.logoDiagnostics?.logoLoadFailureCount,
                    )
                    assertEquals(
                        2,
                        store.uiState.value.guideHealth.logoDiagnostics.logoLoadFailureCount,
                    )
                }
            } finally {
                closeDatabaseAfterWork(
                    scope = scope,
                    db = db,
                    store = store,
                    onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
                )
                Dispatchers.resetMain()
                mainExec.shutdownNow()
                tmpDir.deleteRecursively()
            }
        }

    // ==================== 5. T03 (Converted from RecheckTunerFailure.kt) ====================

    private class TunerFailureFakeServer(var maxTuners: Int = 1) : JellyfinLiveServer {
        val log = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var openMs = 100L
        var closeMs = 10L

        override suspend fun open(
            config: JellyfinConfig,
            itemId: String,
            forceTranscode: Boolean,
            onOpened: (String) -> Unit,
        ): JellyfinPlaybackPlan {
            log += if (forceTranscode) "convert $itemId" else "open $itemId"
            if (itemId == "b") throw IOException("Malformed server response")
            val activeCount = opened.count { it !in closed }
            if (activeCount >= maxTuners) {
                throw IOException("fixture quota reached")
            }
            delay(openMs)
            val id = "$itemId-${opened.size + 1}"
            opened += id
            onOpened(id)
            return JellyfinPlaybackPlan(
                itemId = itemId,
                mediaSourceId = "ms",
                playSessionId = "session-$id",
                directPlayUrl = "https://media.example.com/$id",
                playMethod = if (forceTranscode) JellyfinPlayMethod.TRANSCODE else JellyfinPlayMethod.DIRECT_PLAY,
            )
        }

        override suspend fun close(config: JellyfinConfig, liveStreamId: String): Boolean {
            log += "close $liveStreamId ${config.accessToken}"
            delay(closeMs)
            closed += liveStreamId
            return true
        }

        override suspend fun stopTranscode(config: JellyfinConfig, playSessionId: String) {
            log += "stop $playSessionId"
        }
    }

    private class TunerFixture(
        private val scope: TestScope,
        maxTuners: Int = 1,
    ) {
        val prefs = InMemoryPreferencesStore()
        val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        val server = TunerFailureFakeServer(maxTuners = maxTuners)
        val recoveryActions = mutableListOf<Pair<PlaybackRecoveryAction, String>>()
        val account = JellyfinConfig(
            enabled = true,
            serverUrl = "https://media.example.com",
            userId = "user-a",
            accessToken = "token-a",
            deviceId = "device-1",
        )
        val tuner = JellyfinLiveTuner(
            slots = slots,
            server = server,
            prefs = prefs,
            config = { account },
            requestFor = { ResolvedPlaybackRequest(it.effectiveStreamUrl(), "agent") },
            nowMs = { 1_000_000L },
            serial = StandardTestDispatcher(scope.testScheduler),
            onRecoveryAction = { action, detail -> recoveryActions += action to detail },
        )

        fun show(slot: Int, channel: String, status: SlotPlaybackStatus, connecting: Boolean = false) =
            slots.update { it + (slot to PlayerSlotState(slotId = slot, channelId = channel, status = status, isConnecting = connecting)) }

        suspend fun play(slot: Int, channel: String): String {
            show(slot, channel, SlotPlaybackStatus.IDLE, connecting = true)
            val url = tuner.prepare(slot, channel, ResolvedPlaybackRequest("jellyfin:$channel", "agent"))
                .materializeAsync().url
            show(slot, channel, SlotPlaybackStatus.READY)
            scope.runCurrent()
            return url
        }

        fun assertAllReturned(drainMs: Long = 90_000L) {
            scope.advanceTimeBy(drainMs)
            scope.runCurrent()
            assertEquals(server.opened.sorted(), server.closed.sorted())
            assertEquals(emptySet(), prefs.getStringSet(JellyfinLiveTuner.PREF_OPEN_TUNERS))
            assertFalse(tuner.waitingForPreviousTuner.value)
            assertNull(tuner.statusMessage.value)
        }
    }

    @Test
    fun t03_malformedTunerResponseDuringSlowClosePropagatesRealErrorWithout30sWaitOrBusyLabel() = runTest {
        for (lag in listOf(10L, 30_000L)) {
            val f = TunerFixture(this, maxTuners = 3)
            f.play(0, "a")
            f.server.closeMs = lag
            val before = testScheduler.currentTime
            val outcome = runCatching { f.play(0, "b") }
            val elapsed = testScheduler.currentTime - before

            assertTrue(outcome.isFailure)
            val err = outcome.exceptionOrNull()
            assertNotNull(err)
            assertFalse(
                err is JellyfinTunerBusyException,
                "Malformed server response must NOT be misclassified as JellyfinTunerBusyException (lag=$lag)",
            )
            assertEquals("Malformed server response", err.message)
            assertEquals(
                1,
                f.server.log.count { it == "open b" },
                "Non-quota error must NOT trigger a second retry open (lag=$lag)",
            )
            assertTrue(
                elapsed < 5_000L,
                "Malformed response during ${lag}ms close must NOT wait 30s grace period; elapsed=${elapsed}ms",
            )
            assertFalse(f.tuner.isTunerBusy(0), "isTunerBusy(0) must remain false for malformed response (lag=$lag)")
            f.slots.value = emptyMap()
            f.assertAllReturned()
        }
    }

    // ==================== 6. T05 (Unmetered resume without reopen + 1-conn download preflight) ====================

    @Test
    fun t05_unmeteredPlexLocalResumeDoesNotReopenAndDownloadPreflightPreservesPlaybackOnFailure() {
        val unwritableDownloadsPlatform = object : VodDownloadPlatformHost {
            override fun downloadsDirPath(): String? = null
        }
        runIsolatedStoreTest(vodDownloadPlatform = unwritableDownloadsPlatform) { store, _, engine, _, _, _ ->
            engine.autoEmitReadyOnOpen = true
            engine.ownsCapacityLeaseFlag = false

            // 1. Paused unmetered Plex playback resumes via play() without reopening slot 0.
            val plexItem = PlexMediaItem(
                ratingKey = "px-t05",
                key = "/library/metadata/px-t05",
                type = "movie",
                title = "Unmetered Plex Film",
                durationMs = 3_600_000L,
            )
            val plexPlan = PlexPlaybackPlan(
                ratingKey = "px-t05",
                playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                routeTier = PlexRouteTier.LAN_HTTP,
                primaryUrl = "http://192.168.1.50:32400/library/parts/1/file.mp4",
                apiBaseUrl = "http://192.168.1.50:32400",
                token = "tok",
                sessionIdentifier = "sess-t05",
                isDirectPlay = true,
            )
            val plexTarget = ActivePlaybackTarget.PlexItemTarget(item = plexItem, plan = plexPlan)
            store.singlePlayback.beginLocalTargetTransition(
                target = plexTarget,
                ownerProfileId = UserProfileEntity.DEFAULT_ID,
            ) { cur ->
                cur.copy(
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true, plex = true, localMedia = true),
                    iptvVodEnabled = true,
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = plexItem.title,
                        activeChannelId = plexItem.ratingKey,
                        activeSourceId = "plex",
                        isLiveStream = false,
                        isPlexPlayback = true,
                    ),
                )
            }
            store.singlePlayback.mediaPipelines.startPlexSlotPlayback(
                target = plexTarget,
                preferExtAudio = false,
                initialTitlePositionMs = 15_000L,
                resumePlayback = true,
            )
            assertTrue(awaitCondition { engine.openCalls.size == 1 })
            engine.acquireSlot(0).pause()
            assertFalse(engine.slots.value.getValue(0).isPlaying)

            store.resumeSinglePlayerIfPaused()
            assertEquals(1, engine.openCalls.size, "Paused unmetered Plex resume must NOT reopen slot 0")
            assertTrue(engine.slots.value.getValue(0).isPlaying, "Paused unmetered Plex must resume in-place")

            // 2. Paused unmetered Local Media playback resumes via play() without reopening slot 0.
            val localTarget = ActivePlaybackTarget.LocalMediaItem(
                editionId = "ed-t05",
                rootId = "root-t05",
                title = "Local Unmetered Film",
                partAssetIds = listOf("a1"),
                activePartIndex = 0,
                partAccessRefs = listOf("file:///local/film.mkv"),
                durationMs = 3_600_000L,
            )
            store.singlePlayback.beginLocalTargetTransition(
                target = localTarget,
                ownerProfileId = UserProfileEntity.DEFAULT_ID,
            ) { cur ->
                cur.copy(
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = localTarget.title,
                        activeChannelId = localTarget.editionId,
                        activeSourceId = "local_media",
                        isLiveStream = false,
                    ),
                )
            }
            store.singlePlayback.dispatchSlot0Open(
                request = ResolvedPlaybackRequest(url = "file:///local/film.mkv", userAgent = "agent", quota = null),
                channelId = localTarget.editionId,
                isLive = false,
                playWhenReady = true,
                startPositionMs = 30_000L,
            )
            assertTrue(awaitCondition { engine.openCalls.size == 2 })
            engine.acquireSlot(0).pause()
            assertFalse(engine.slots.value.getValue(0).isPlaying)

            store.resumeSinglePlayerIfPaused()
            assertEquals(2, engine.openCalls.size, "Paused unmetered Local Media resume must NOT reopen slot 0")
            assertTrue(engine.slots.value.getValue(0).isPlaying, "Paused unmetered Local Media must resume in-place")

            // 3. 1-connection IPTV VOD download preflight failure (unwritable storage) preserves active viewing!
            engine.enforceStreamCapacity = true
            val src = PlaylistSourceEntity(
                id = "src-1conn-fail",
                name = "OneConn",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                maxConnections = 1,
                enabled = true,
            )
            val vodItem = VodCatalogItem(
                id = "vod-preflight",
                sourceId = "src-1conn-fail",
                kind = VodKind.MOVIE,
                title = "Protected Playback",
                categoryId = "cat-1",
                categoryName = "Drama",
                streamRef = "https://example.com/movie.mp4",
            )
            store.uiStateAccess.update {
                it.copy(
                    sources = listOf(src),
                    iptvVodEnabled = true,
                    enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                )
            }
            store.openIptvVodPlayback(vodItem)
            assertTrue(awaitCondition { engine.openCalls.size == 3 })
            val viewerOwner = engine.capacityLeaseOwner(0)
            assertTrue(StreamCapacity.device.owns(viewerOwner))

            val started = store.downloadActiveIptvVodItem()
            assertFalse(started, "Download preflight with unavailable downloads dir must fail before closing playback")
            assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen, "Failed preflight must keep single player open")
            assertTrue(store.activeTarget is ActivePlaybackTarget.IptvVodItem, "Failed preflight must preserve active target")
            assertTrue(StreamCapacity.device.owns(viewerOwner), "Failed preflight must preserve active slot 0 lease")
        }
    }

    // ==================== 7. D06 (In-app reminder delivery conditional trigger ack) ====================

    @Test
    fun d06_inAppReminderDeliveryUsesConditionalTriggerAck() = runBlocking {
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-d06-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val t1 = 1_796_500_000L
            val t2 = t1 + 1_800L
            val reminderId = "follow_rule1_ch1_1"
            val initialReminder = ReminderEntity(
                reminderId = reminderId,
                title = "Finals Game",
                subtitle = "Channel 1",
                channelId = "ch-1",
                gameId = "",
                triggerEpochSec = t1,
                fired = false,
            )
            val rows = ConcurrentHashMap<String, ReminderEntity>().apply {
                put(reminderId, initialReminder)
            }
            val conditionalCalls = CopyOnWriteArrayList<Pair<String, Long>>()
            val cancelledAlarms = CopyOnWriteArrayList<String>()

            val fakeStore = object : ReminderStore {
                override suspend fun pruneExpired(cutoffSec: Long) = Unit
                override suspend fun getById(reminderId: String): ReminderEntity? = rows[reminderId]
                override suspend fun upsert(reminder: ReminderEntity) {
                    rows[reminder.reminderId] = reminder
                }
                override suspend fun markFired(reminderId: String) {
                    rows.computeIfPresent(reminderId) { _, cur -> cur.copy(fired = true) }
                }
                override suspend fun markFiredIfTriggerMatches(
                    reminderId: String,
                    expectedTriggerEpochSec: Long,
                ): Int {
                    conditionalCalls.add(reminderId to expectedTriggerEpochSec)
                    var updated = 0
                    rows.computeIfPresent(reminderId) { _, cur ->
                        if (!cur.fired && cur.triggerEpochSec == expectedTriggerEpochSec) {
                            updated = 1
                            cur.copy(fired = true)
                        } else {
                            cur
                        }
                    }
                    return updated
                }
                override suspend fun deleteById(reminderId: String) {
                    rows.remove(reminderId)
                }
                override suspend fun channelById(channelId: String): ChannelEntity? = null
                override suspend fun customGroupFor(channelId: String): String? = null
            }
            val fakeAlarms = object : ReminderAlarms {
                override var activeBannerReminderId: String? = null
                override fun schedule(reminder: ReminderEntity): Boolean = true
                override fun cancel(reminderId: String) {
                    cancelledAlarms.add(reminderId)
                }
                override fun postNotificationNow(reminder: ReminderEntity): Boolean = true
                override fun parentRules(): ParentRules = ParentRules()
                override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
                override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
            }
            val channel = ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-1",
                streamRef = "https://example.invalid/live/1.ts",
                title = "Channel 1",
                bucket = "Sports",
            )
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = true),
                    allEnabledChannels = listOf(channel),
                    visibleChannels = listOf(channel),
                    reminders = listOf(initialReminder),
                    activeReminderBanner = ReminderBannerState(
                        reminder = initialReminder,
                        channelTitle = "Channel 1",
                        missed = false,
                    ),
                ),
            )
            val controller = ReminderController(
                parent = parent,
                ui = ui,
                host = object : ReminderHost {
                    override fun isHostForeground() = true
                    override fun isSavedRecordingOpen() = false
                    override fun enabledChannel(channelId: String) = if (channelId == "ch-1") channel else null
                    override fun hasEnabledChannel(channelId: String) = channelId == "ch-1"
                    override fun allowsChannelId(channelId: String) = true
                    override fun tune(channel: ChannelEntity, gameId: String?) = Unit
                },
                store = fakeStore,
                alarms = fakeAlarms,
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = StubStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { t1 * 1000L },
            )

            // Simulate a concurrent guide reschedule postponing triggerEpochSec from t1 -> t2 BEFORE banner ack runs.
            rows[reminderId] = initialReminder.copy(triggerEpochSec = t2, fired = false)

            withContext(mainDisp) {
                controller.dismissReminderBanner(acknowledge = true)
            }
            withTimeout(5_000L) {
                while (conditionalCalls.isEmpty()) delay(10L)
            }
            assertEquals(listOf(reminderId to t1), conditionalCalls.toList())
            assertFalse(
                rows.getValue(reminderId).fired,
                "Conditional trigger ack for t1 must NOT mark postponed t2 occurrence fired",
            )
            assertEquals(t2, rows.getValue(reminderId).triggerEpochSec)
            assertTrue(
                cancelledAlarms.isEmpty(),
                "Alarm for postponed t2 occurrence must NOT be cancelled when t1 ack loses race",
            )

            // Now acknowledge a banner matching the current trigger t2 -> succeeds and cancels alarm.
            val postponedReminder = rows.getValue(reminderId)
            ui.update {
                it.copy(
                    reminders = listOf(postponedReminder),
                    activeReminderBanner = ReminderBannerState(
                        reminder = postponedReminder,
                        channelTitle = "Channel 1",
                        missed = false,
                    ),
                )
            }
            withContext(mainDisp) {
                controller.dismissReminderBanner(acknowledge = true)
            }
            withTimeout(5_000L) {
                while (cancelledAlarms.isEmpty()) delay(10L)
            }
            assertTrue(rows.getValue(reminderId).fired, "Matching triggerEpochSec t2 ack must mark fired")
            assertEquals(listOf(reminderId), cancelledAlarms.toList())
        } finally {
            parent.coroutineContext[Job]?.cancel()
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    // ==================== 8. D07 (Foreground AutoDvrDelegate ID-based retime without self-overlap) ====================

    @Test
    fun d07_autoDvrDelegateRetimesViaIdBasedPlatformMethodWithoutSelfOverlap() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-d07-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val nowMs = 1_796_500_000_000L
            val nowSec = nowMs / 1000L
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-d07",
                sourceId = "s1",
                streamRef = "https://example.invalid/live/d07.ts",
                tvgId = "d07",
                tvgIdLower = "d07",
                title = "News HD",
                bucket = "News",
            )
            val rule = AutoDvrRuleEntity(
                id = "rule-d07",
                label = "Prime News",
                ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                matchQuery = "Prime News",
                channelId = "ch-d07",
                prePaddingMinutes = 0,
                postPaddingMinutes = 0,
                enabled = true,
            )
            val origStartSec = nowSec + 3_600L
            val origEndSec = nowSec + 7_200L
            val shiftedStartSec = origStartSec + 1_800L
            val shiftedEndSec = origEndSec + 1_800L

            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.autoDvrRuleDao().upsert(rule)
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "d07",
                        startEpochSec = shiftedStartSec,
                        endEpochSec = shiftedEndSec,
                        title = "Prime News Extended",
                        catchupId = "uid-d07-1",
                    ),
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec-d07",
                    channelId = "ch-d07",
                    sourceId = "s1",
                    channelTitle = "News HD",
                    groupKey = "News",
                    feedKey = ch.canonicalKey,
                    title = "Prime News",
                    startMs = origStartSec * 1000L,
                    endMs = origEndSec * 1000L,
                    status = Recording.SCHEDULED,
                    autoRuleId = "rule-d07",
                    programUid = "uid-d07-1",
                    userOverridden = false,
                ),
            )

            val platform = RecordingStubDvrPlatform().apply { handleRetimeInPlatform = true }
            val ui = FakeUi(
                MainUiState(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                ),
            )
            val delegate = AutoDvrDelegate(
                ctx = DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = platform,
                    secretStore = StubSmbSecrets(),
                    dbProvider = { db },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = mainDisp),
                    strings = StubStrings,
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = mainDisp,
                    nowMs = { nowMs },
                    sourceSecretProvider = null,
                    dispatcharrDvrClient = DispatcharrDvrClient(),
                ),
            )

            delegate.evaluateAutoDvrRules()
            withTimeout(5_000L) {
                while (db.recordingDao().find("rec-d07")?.startMs != shiftedStartSec * 1000L) {
                    delay(15L)
                }
            }
            val updated = assertNotNull(db.recordingDao().find("rec-d07"))
            assertEquals(shiftedStartSec * 1000L, updated.startMs)
            assertEquals(shiftedEndSec * 1000L, updated.endMs)
            assertEquals("Prime News Extended", updated.title)
            assertEquals(listOf("rec-d07"), platform.retimedIds.toList(), "Must retime via ID-based retimeAutoDvrRecording")
            assertTrue(
                platform.autoScheduled.isEmpty(),
                "Retime must NEVER call scheduleAutoDvrRecording (avoids self-overlap conflict)",
            )
        } finally {
            try {
                closeDatabaseAfterWork(scope = parent, db = db)
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }

    // ==================== 9. G03 (Opaque Jellyfin transcode route stays unconfirmed until decoder confirms) ====================

    private class DiagnosticSlot0Engine : PlaybackEngine {
        private val delegate = StoreTestPlaybackEngine().apply { autoEmitReadyOnOpen = true }
        @Volatile
        var slot0Diagnostics: StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot(
            videoWidth = 1920,
            videoHeight = 1080,
            frameRate = 24f,
            videoMime = "",
            videoCodec = "",
            videoBitrateKbps = 0,
            bitrateEstimated = false,
            audioMime = "",
            audioChannels = 2,
            audioSampleRateHz = 48_000,
            bufferedDurationMs = 0L,
            droppedFrames = 0,
            decoderMode = "HARDWARE",
            isLive = false,
            playbackSpeed = 1f,
        )

        val openCalls get() = delegate.openCalls
        override val slots: StateFlow<Map<Int, PlayerSlotState>> get() = delegate.slots
        override fun acquireSlot(slotId: Int): PlayerSlotHandle {
            val base = delegate.acquireSlot(slotId)
            if (slotId != 0) return base
            return object : PlayerSlotHandle by base {
                override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = slot0Diagnostics
            }
        }
        override fun releaseSlot(slotId: Int) = delegate.releaseSlot(slotId)
        override fun supportsSoftwareVideoDecoder(): Boolean = delegate.supportsSoftwareVideoDecoder()
        override fun recommendedMaxMultiViewSlots(): Int = delegate.recommendedMaxMultiViewSlots()
        override fun addListener(listener: PlaybackEngineListener) = delegate.addListener(listener)
        override fun removeListener(listener: PlaybackEngineListener) = delegate.removeListener(listener)
        override fun releaseAll() = delegate.releaseAll()
        fun emitFirstFrame() = delegate.emitFirstFrame()
        fun emitVideoFormatChanged(width: Int, height: Int, fps: Int, fpsFloat: Float, dar: Float, hdr: String) {
            delegate.listeners.forEach { it.onVideoFormatChanged(0, width, height, fps, fpsFloat, dar, hdr) }
        }
    }

    @Test
    fun g03_opaqueJellyfinTranscodeRouteStaysConversionRequestedUntilDecoderConfirms() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-r2-g03-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("r2-g03-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val engine = DiagnosticSlot0Engine()
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = InMemoryPreferencesStore(),
            dbProvider = { db },
            playbackEngine = engine,
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                val jfItem = JellyfinItem(
                    id = "jf-g03",
                    name = "Opaque Route Film",
                    type = "Movie",
                    runTimeTicks = 36_000_000_000L,
                )
                val opaquePlan = JellyfinPlaybackPlan(
                    itemId = "jf-g03",
                    mediaSourceId = "ms-g03",
                    playSessionId = "ps-g03",
                    directPlayUrl = "http://192.168.1.50:8096/Videos/jf-g03/stream",
                    transcodeHlsUrl = "http://192.168.1.50:8096/videos/jf-g03/master.m3u8?MediaSourceId=ms-g03&PlaySessionId=ps-g03",
                    supportsDirectPlay = false,
                    allowPrivateLan = true,
                    playMethod = JellyfinPlayMethod.TRANSCODE,
                    mediaStreams = listOf(
                        JellyfinMediaStream(index = 0, type = "Video", codec = "hevc"),
                        JellyfinMediaStream(index = 1, type = "Audio", codec = "aac"),
                    ),
                    conversionEvidence = ConversionEvidence.UNKNOWN,
                )
                val target = ActivePlaybackTarget.JellyfinItemTarget(
                    item = jfItem,
                    plan = opaquePlan,
                    usingTranscode = true,
                )
                store.singlePlayback.beginLocalTargetTransition(
                    target = target,
                    ownerProfileId = UserProfileEntity.DEFAULT_ID,
                ) { cur ->
                    cur.copy(
                        enabledModules = EnabledAppModules(jellyfin = true),
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = jfItem.name,
                            activeChannelId = jfItem.id,
                            activeSourceId = "jellyfin",
                            isLiveStream = false,
                            isJellyfinPlayback = true,
                        ),
                    )
                }

                store.singlePlayback.mediaPipelines.startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = false,
                    initialStartPositionMs = 0L,
                    resumePlayback = true,
                    preserveTrackOverrides = false,
                )
                assertTrue(awaitCondition { engine.openCalls.size == 1 })

                    // Before decoder evidence (and even after first frame with empty codec), route stays unconfirmed.
                engine.emitFirstFrame()
                assertFalse(
                    store.uiState.value.singlePlayer.isJellyfinTranscoding,
                    "LOW-30: Opaque UNKNOWN Jellyfin route must NOT set isJellyfinTranscoding=true before decoder confirms",
                )
                val initialSummary = assertNotNull(store.playbackDiagnosticsFlow.value.routeSummary)
                assertEquals(ConversionEvidence.UNKNOWN, initialSummary.conversionEvidence)
                assertEquals("", initialSummary.confirmedMethod)
                val initialText = com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter.formatViewerExplanation(initialSummary)
                assertTrue(
                    "Conversion requested." in initialText,
                    "Opaque Jellyfin transcode route must say 'Conversion requested.', got: $initialText",
                )
                assertFalse(
                    "Video converted" in initialText,
                    "Opaque Jellyfin transcode route must NOT claim 'Video converted' before decoder evidence: $initialText",
                )

                // Same-codec decoder output (hevc -> hevc) must keep UNKNOWN route unconfirmed.
                engine.slot0Diagnostics = engine.slot0Diagnostics.copy(
                    videoMime = "video/hevc",
                    videoCodec = "hevc",
                    videoBitrateKbps = 6_000,
                    audioMime = "audio/mp4a-latm",
                    bufferedDurationMs = 5_000L,
                )
                engine.emitVideoFormatChanged(1920, 1080, 24, 24f, 16f / 9f, "SDR")
                assertTrue(awaitCondition { store.uiState.value.singlePlayer.decodedWidth == 1920 })
                assertEquals(
                    ConversionEvidence.UNKNOWN,
                    store.playbackDiagnosticsFlow.value.routeSummary?.conversionEvidence,
                    "Same-codec decoder output (hevc -> hevc) must NOT escalate UNKNOWN to DECODER_OBSERVED_TRANSCODE",
                )

                // Decoder reports H.264 output for HEVC source -> upgrades to DECODER_OBSERVED_TRANSCODE.
                engine.slot0Diagnostics = engine.slot0Diagnostics.copy(
                    videoMime = "video/avc",
                    videoCodec = "h264",
                    videoBitrateKbps = 6_000,
                    audioMime = "audio/mp4a-latm",
                    bufferedDurationMs = 5_000L,
                )
                engine.emitVideoFormatChanged(1920, 1080, 24, 24f, 16f / 9f, "SDR")

                assertTrue(
                    awaitCondition {
                        store.playbackDiagnosticsFlow.value.routeSummary?.conversionEvidence ==
                            ConversionEvidence.DECODER_OBSERVED_TRANSCODE
                    },
                )
                val confirmedSummary = assertNotNull(store.playbackDiagnosticsFlow.value.routeSummary)
                assertEquals(ConversionEvidence.DECODER_OBSERVED_TRANSCODE, confirmedSummary.conversionEvidence)
                assertEquals("TRANSCODE", confirmedSummary.confirmedMethod)
                val confirmedText = com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter.formatViewerExplanation(confirmedSummary)
                assertTrue(
                    "Video converted" in confirmedText,
                    "After decoder observes h264 vs source hevc, summary must report 'Video converted', got: $confirmedText",
                )
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    // ==================== 10. Wave 3 Targeted Regression Suite (C-H1/C-H2/C-H6/C-M2/C-M9/C-M10/S01) ====================

    @Test
    fun cH1_transientSecretStoreNullNeverQuarantinesValidPendingBooking() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("w3-ch1-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val nowMs = 1_796_500_000_000L
            val binding = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com")
            val reqId = "db_disp-1_42_valid_1"
            db.dispatcharrPendingBookingDao().upsert(
                DispatcharrPendingBookingEntity(
                    requestId = reqId,
                    sourceId = "disp-1",
                    channelId = 42,
                    programTitle = "Finals",
                    rawStartEpochSec = nowMs / 1000L + 600L,
                    rawEndEpochSec = nowMs / 1000L + 4_200L,
                    paddedStartEpochSec = nowMs / 1000L + 600L,
                    paddedEndEpochSec = nowMs / 1000L + 4_200L,
                    submittedAtEpochMs = nowMs,
                    status = DispatcharrPendingBookingEntity.STATUS_CHECKING,
                    destinationBindingKey = binding,
                ),
            )
            val failingSecrets = object : com.dialbird.app.data.config.SourceSecretProvider {
                override fun getSecrets(sourceId: String): SourceSecrets =
                    throw IllegalStateException("Transient secret store unavailable")
                override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
                override fun deleteSecrets(sourceId: String) = Unit
                override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
            }
            val delegate = DispatcharrDvrDelegate(
                DvrSharedContext(
                    scope = parent,
                    ui = FakeUi(),
                    host = StubDvrHost(),
                    platform = RecordingStubDvrPlatform(),
                    secretStore = StubSmbSecrets(),
                    dbProvider = { db },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = mainDisp),
                    strings = StubStrings,
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = mainDisp,
                    nowMs = { nowMs },
                    sourceSecretProvider = failingSecrets,
                    dispatcharrDvrClient = DispatcharrDvrClient(),
                ),
            )
            delegate.refreshPendingBookings()
            assertEquals(
                DispatcharrPendingBookingEntity.STATUS_CHECKING,
                db.dispatcharrPendingBookingDao().getByRequestId(reqId)?.status,
                "Transient getSecrets() failure must NEVER permanently quarantine valid pending bookings",
            )
        } finally {
            closeDatabaseAfterWork(scope = parent, db = db)
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun cH6_tmdbMovieAndTvSameNumericIdNeverCollide() {
        val plexMovie = com.dialbird.app.vm.ux.WorkCopyOption(
            copyKey = "plex:1",
            workGroupKey = "tmdb:movie:1396",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "plex:srv:u",
            itemId = "1",
            title = "Movie 1396",
            externalIds = mapOf("tmdb" to "movie:1396"),
            profileId = UserProfileEntity.DEFAULT_ID,
            underlyingItem = UnifiedContinueWatchingItem(
                key = "plex:1",
                source = ContinueWatchingSource.PLEX,
                title = "Movie 1396",
                positionMs = 10_000L,
                durationMs = 6_000_000L,
                updatedAtEpochMs = 1_000L,
                completionPercent = 1,
                plexItem = PlexMediaItem(ratingKey = "1", key = "/m/1", type = "movie", title = "Movie 1396"),
            ),
        )
        val localTv = com.dialbird.app.vm.ux.WorkCopyOption(
            copyKey = "local:tv1",
            workGroupKey = "tmdb:tv:1396",
            sourceKind = WorkCopySourceKind.LOCAL_FILE,
            accountScope = "local:dev:root",
            itemId = "tv1",
            title = "TV Series 1396",
            externalIds = mapOf("tmdb" to "tv:1396"),
            profileId = UserProfileEntity.DEFAULT_ID,
        )
        val groups = com.dialbird.app.vm.ux.WorkCopyGroupingService.projectWorkCopyGroups(
            profileId = UserProfileEntity.DEFAULT_ID,
            copies = listOf(plexMovie, localTv),
        )
        assertEquals(
            2,
            groups.size,
            "TMDB movie:1396 and tv:1396 MUST stay in separate groups",
        )
        assertEquals(
            "series:81189",
            com.dialbird.app.vm.ux.WorkCopyGroupingService.extractReliableExternalIds("tvdb://series/81189")["tvdb"],
            "TVDB GUID extractor must preserve typed prefix and numeric ID",
        )
        assertEquals(
            "81189",
            com.dialbird.app.vm.ux.WorkCopyGroupingService.extractReliableExternalIds("tvdb://81189")["tvdb"],
            "TVDB GUID extractor must keep plain numeric ID",
        )
    }

    @Test
    fun cM9_tunerCapacityClassifierHandlesJsonWrappedBusyAndRejectsGenericLimits() {
        assertTrue(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("All tuners busy (error decoding JSON body)")))
        assertTrue(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("HTTP 503 tuner capacity exceeded")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("HTTP 429 rate limit reached")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("No available stream for channel")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("Tuner unavailable")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("HTTP 401 unauthorized")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("HTTP 404 not found")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(IOException("HTTP 500 internal server error")))
        assertFalse(JellyfinLiveTuner.isPositiveTunerCapacityError(SerializationException("Unexpected JSON token")))
    }

    @Test
    fun cM10_autoDvrRetimeMatchingPlatformRowSkipsFallbackAndMismatchReArms() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("w3-cm10-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val nowMs = 1_796_500_000_000L
            val nowSec = nowMs / 1000L
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-cm10",
                sourceId = "s1",
                streamRef = "https://example.invalid/live/cm10.ts",
                tvgId = "cm10",
                tvgIdLower = "cm10",
                title = "News",
                bucket = "News",
            )
            val rule = AutoDvrRuleEntity(
                id = "rule-cm10",
                label = "Prime",
                ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                matchQuery = "Prime",
                channelId = "ch-cm10",
                enabled = true,
            )
            val origStart = (nowSec + 3_600L) * 1000L
            val origEnd = (nowSec + 7_200L) * 1000L
            val shiftedStart = (nowSec + 5_400L) * 1000L
            val shiftedEnd = (nowSec + 9_000L) * 1000L
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.autoDvrRuleDao().upsert(rule)
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "cm10",
                        startEpochSec = shiftedStart / 1000L,
                        endEpochSec = shiftedEnd / 1000L,
                        title = "Prime Retimed",
                        catchupId = "uid-cm10",
                    ),
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec-cm10",
                    channelId = "ch-cm10",
                    sourceId = "s1",
                    channelTitle = "News",
                    groupKey = "News",
                    feedKey = ch.canonicalKey,
                    title = "Prime",
                    startMs = origStart,
                    endMs = origEnd,
                    status = Recording.SCHEDULED,
                    autoRuleId = "rule-cm10",
                    programUid = "uid-cm10",
                    alarmRevision = 1L,
                    appliedAlarmRevision = 1L,
                ),
            )
            // Case 1: Platform updates Room atomically and marks appliedAlarmRevision -> no fallback reschedule.
            val matchingPlatform = object : RecordingStubDvrPlatform() {
                override suspend fun retimeAutoDvrRecording(
                    recordingId: String,
                    newStartMs: Long,
                    newEndMs: Long,
                    newTitle: String,
                    programUid: String,
                ): Boolean {
                    retimedIds.add(recordingId)
                    db.recordingDao().updateScheduledWindow(recordingId, newStartMs, newEndMs, newTitle, programUid)
                    val cur = db.recordingDao().find(recordingId)!!
                    db.recordingDao().markAlarmRevisionApplied(recordingId, cur.alarmRevision)
                    return true
                }
            }
            var fallbackRescheduled = 0
            val ui = FakeUi(MainUiState(sources = listOf(src), allEnabledChannels = listOf(ch), visibleChannels = listOf(ch)))
            val delegate = AutoDvrDelegate(
                ctx = DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = matchingPlatform,
                    secretStore = StubSmbSecrets(),
                    dbProvider = { db },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = mainDisp),
                    strings = StubStrings,
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = mainDisp,
                    nowMs = { nowMs },
                    sourceSecretProvider = null,
                    dispatcharrDvrClient = DispatcharrDvrClient(),
                ),
                rescheduleRetimedRecording = { fallbackRescheduled++ },
            )
            delegate.evaluateAutoDvrRules()
            withTimeout(5_000L) {
                while (db.recordingDao().find("rec-cm10")?.startMs != shiftedStart) delay(15L)
            }
            val after = assertNotNull(db.recordingDao().find("rec-cm10"))
            assertEquals(shiftedStart, after.startMs)
            assertEquals(2L, after.alarmRevision)
            assertEquals(2L, after.appliedAlarmRevision)
            assertEquals(0, fallbackRescheduled, "Matching platform retime must NOT invoke fallback rescheduler")

            // Case 2: Platform returns true WITHOUT updating Room -> fallback persists AND invokes rescheduler.
            val secondShiftStart = (nowSec + 6_000L) * 1000L
            val secondShiftEnd = (nowSec + 9_600L) * 1000L
            val oldEpg = db.epgProgramDao().getOverlappingForChannel("s1", "cm10", shiftedStart / 1000L - 10L, shiftedEnd / 1000L + 10L)
            db.epgProgramDao().deleteByIds(oldEpg.map { it.id })
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "cm10",
                        startEpochSec = secondShiftStart / 1000L,
                        endEpochSec = secondShiftEnd / 1000L,
                        title = "Prime Retimed Again",
                        catchupId = "uid-cm10",
                    ),
                ),
            )
            val mismatchPlatform = RecordingStubDvrPlatform().apply { handleRetimeInPlatform = true }
            val delegateMismatch = AutoDvrDelegate(
                ctx = DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = mismatchPlatform,
                    secretStore = StubSmbSecrets(),
                    dbProvider = { db },
                    configMutex = Mutex(),
                    toasts = ToastController(parent, mainImmediate = mainDisp),
                    strings = StubStrings,
                    ioDispatcher = Dispatchers.IO,
                    mainImmediate = mainDisp,
                    nowMs = { nowMs },
                    sourceSecretProvider = null,
                    dispatcharrDvrClient = DispatcharrDvrClient(),
                ),
                rescheduleRetimedRecording = { fallbackRescheduled++ },
            )
            delegateMismatch.evaluateAutoDvrRules()
            withTimeout(5_000L) {
                while (fallbackRescheduled == 0) delay(15L)
            }
            assertEquals(1, fallbackRescheduled, "Mismatched handledByPlatform=true must re-arm via fallback rescheduler")
        } finally {
            closeDatabaseAfterWork(scope = parent, db = db)
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }

    @Test
    fun s01_partialDamagePerStoreRepairNeverWipesUnreadableStore() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-w3-s01-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("w3-s01-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        Dispatchers.setMain(mainDisp)
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = PipFakeSlot0Engine(),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                // Watchlist: UnreadableBase; Followed: valid base + corrupt delta (RecoverableBase).
                UxPreferencesStore.replaceFollowedProgrammesAll(
                    prefs,
                    listOf(
                        FollowedProgrammeRule(
                            id = "f1",
                            profileId = UserProfileEntity.DEFAULT_ID,
                            titleQuery = "Playoffs",
                        ),
                    ),
                )
                prefs.edit(commit = true) {
                    putString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, "{unreadable-watchlist")
                    remove(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON + "_edits")
                    putString(UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON + "_edits", "{corrupt-follow-edits")
                }
                val before = store.refreshPersonalizationHealth()
                assertTrue(before.watchlistDamaged)
                assertFalse(before.canKeepRecoverableWatchlist)
                assertTrue(before.followedDamaged)
                assertTrue(before.canKeepRecoverableFollowed)

                // Safe legacy wrapper with keepRecoverableBase=true repairs ONLY followed, leaving unreadable watchlist intact.
                val after = store.repairPersonalizationStore(
                    watchlist = true,
                    followed = true,
                    keepRecoverableBase = true,
                )
                assertTrue(after.watchlistDamaged, "Unreadable watchlist MUST remain untouched when keepRecoverableBase=true")
                assertEquals("{unreadable-watchlist", prefs.getString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, ""))
                assertFalse(after.followedDamaged, "Recoverable followed store should be repaired cleanly")
                assertEquals(1, UxPreferencesStore.readFollowedProgrammes(prefs).size)

                // Direct per-store call asking to keep base on unreadable watchlist also refuses to wipe it.
                val stillDamaged = store.repairPersonalizationPerStore(
                    repairWatchlist = true,
                    keepWatchlistBase = true,
                    repairFollowed = false,
                    keepFollowedBase = false,
                )
                assertTrue(stillDamaged.watchlistDamaged)
                assertEquals("{unreadable-watchlist", prefs.getString(UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON, ""))
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun cH2_refreshIfProfileMatchesNeverFlipsActiveProfileAndD06RejectsDeletedAndStaleTrigger() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("w3-ch2-d06-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            // C-H2: LocalMediaController switched to prof-2 must ignore refreshIfProfileMatches("default").
            val controller = LocalMediaController(
                parent = parent,
                dbProvider = { db },
                ioDispatcher = Dispatchers.IO,
                initialProfileId = UserProfileEntity.DEFAULT_ID,
            )
            controller.onProfileChanged("prof-2")
            assertEquals("prof-2", controller.activeProfileId)
            controller.refreshIfProfileMatches(UserProfileEntity.DEFAULT_ID)
            assertEquals(
                "prof-2",
                controller.activeProfileId,
                "refreshIfProfileMatches(oldProfile) must NEVER overwrite activeProfileId",
            )
            controller.onCleared()

            // D06 (C-M2 & LOW-25): Deleted row in store does not pop banner; stale alarm trigger rejected.
            val t1 = 1_796_500_000L
            val t2 = t1 + 1_800L
            val staleRem = ReminderEntity(
                reminderId = "rem-stale",
                title = "Game",
                subtitle = "Ch 1",
                channelId = "ch-1",
                gameId = "",
                triggerEpochSec = t1,
                fired = false,
            )
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = true),
                    reminders = listOf(staleRem.copy(triggerEpochSec = t2)),
                    allEnabledChannels = listOf(
                        ChannelEntity(
                            channelId = "ch-1",
                            sourceId = "src-1",
                            streamRef = "https://example.invalid/1.ts",
                            title = "Ch 1",
                            bucket = "Sports",
                        ),
                    ),
                ),
            )
            val deletedStore = object : ReminderStore {
                override suspend fun pruneExpired(cutoffSec: Long) = Unit
                override suspend fun getById(reminderId: String): ReminderEntity? = null
                override suspend fun upsert(reminder: ReminderEntity) = Unit
                override suspend fun markFired(reminderId: String) = Unit
                override suspend fun deleteById(reminderId: String) = Unit
                override suspend fun channelById(channelId: String): ChannelEntity? = null
                override suspend fun customGroupFor(channelId: String): String? = null
            }
            val fakeAlarms = object : ReminderAlarms {
                override var activeBannerReminderId: String? = null
                override fun schedule(reminder: ReminderEntity) = true
                override fun cancel(reminderId: String) = Unit
                override fun postNotificationNow(reminder: ReminderEntity) = true
                override fun parentRules() = ParentRules()
                override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
                override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
            }
            val ch = ui.value.allEnabledChannels.single()
            val remCtrl = ReminderController(
                parent = parent,
                ui = ui,
                host = object : ReminderHost {
                    override fun isHostForeground() = true
                    override fun isSavedRecordingOpen() = false
                    override fun enabledChannel(channelId: String) = if (channelId == "ch-1") ch else null
                    override fun hasEnabledChannel(channelId: String) = channelId == "ch-1"
                    override fun allowsChannelId(channelId: String) = true
                    override fun tune(channel: ChannelEntity, gameId: String?) = Unit
                },
                store = deletedStore,
                alarms = fakeAlarms,
                toasts = ToastController(parent, mainImmediate = mainDisp),
                strings = StubStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { t1 * 1000L },
                watcherPollIntervalMs = 50L,
            )
            assertFalse(
                remCtrl.handleForegroundAlarmReminderSync(staleRem),
                "LOW-25: Stale OS alarm with old triggerEpochSec must be rejected",
            )
            ui.update { it.copy(reminders = listOf(staleRem)) }
            withContext(mainDisp) { remCtrl.startReminderWatcher() }
            delay(150L)
            assertNull(
                ui.value.activeReminderBanner,
                "C-M2: Watcher must NOT pop banner when store.getById returns null (deleted reminder)",
            )
            remCtrl.stopWatcher()
            remCtrl.onCleared()
        } finally {
            closeDatabaseAfterWork(scope = parent, db = db)
            mainDisp.close()
            mainExec.shutdownNow()
        }
    }
}
