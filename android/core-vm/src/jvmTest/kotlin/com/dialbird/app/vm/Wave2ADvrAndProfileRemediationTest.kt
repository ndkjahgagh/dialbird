package com.dialbird.app.vm

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UserSyncTombstoneState
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.shutdownForTest
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.dvr.AutoDvrDelegate
import com.dialbird.app.vm.dvr.DispatcharrDvrDelegate
import com.dialbird.app.vm.dvr.DvrSharedContext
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent asserting regression tests for Wave 2A Worker 2A-2 deliverables:
 * - D01: Dispatcharr durable pending booking persistence, timeout/restart reconciliation,
 *   ambiguous manual-review state, definitive 4xx refusal, and dismiss.
 * - D02 / D07: Auto-DVR unconditional rating backfill (even locked / empty rules), T01 hold protection,
 *   rule explanations, guide-shift retiming, and `userOverridden` preservation.
 * - S06: Deleting a non-default profile clears lingering child tombstones while preserving `profileTombstones`.
 */
class Wave2ADvrAndProfileRemediationTest {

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

    private class StubDvrPlatform : DvrPlatform {
        val autoScheduled = CopyOnWriteArrayList<Recording>()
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
    fun d01DispatcharrPendingBookingSurvivesTimeoutReconcilesAndHandlesAmbiguousAndRefusal() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("d01-dispatcharr-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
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
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        val bodyStr = buf.readUtf8()
                        Regex(""""dialbird_request_id"\s*:\s*"([^"]+)"""").find(bodyStr)?.groupValues?.get(1)?.let {
                            capturedReqId.set(it)
                        }
                        when (mode.get()) {
                            "TIMEOUT_AFTER_CREATE" -> {
                                // Simulate server creating the recording just before the socket times out,
                                // and subsequent immediate reconcile GET also failing transiently once.
                                throw IOException("Read timed out")
                            }
                            "REFUSED_422" -> resp(422, """{"detail":"invalid schedule"}""")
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
            val startSec = startMs / 1000L
            val endSec = endMs / 1000L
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
                    platform = StubDvrPlatform(),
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

            // 1. Timeout after POST persists durable CHECKING pending booking in Room & StateFlow.
            val delegate1 = buildDelegate()
            val err1 = delegate1.scheduleDispatcharrRecording(ch, "Finals Game", startMs, endMs, 0, 0)
            assertNotNull(err1, "timeout must return error")
            assertEquals(1, postCount.get())
            val reqId = capturedReqId.get()
            assertTrue(reqId.startsWith("db_disp-1_42_"), "must send deterministic dialbird_request_id")
            val persisted = assertNotNull(db.dispatcharrPendingBookingDao().getByRequestId(reqId))
            assertEquals(DispatcharrPendingBookingEntity.STATUS_CHECKING, persisted.status)
            assertEquals(listOf(reqId), delegate1.pendingBookings.value.map { it.requestId })

            // 2. Simulate process restart with a fresh delegate: server now exposes the created recording ->
            // reconcilePendingBookings adopts it with Tier 1 requestId match & zero duplicate POSTs!
            recordingsJson.set(
                """[{"id":77,"channel":42,"channel_name":"Arena","title":"Finals Game","start_time":"$startSec","end_time":"$endSec","status":"scheduled","custom_properties":{"dialbird_request_id":"$reqId"}}]""",
            )
            val delegate2 = buildDelegate()
            delegate2.reconcilePendingBookings("disp-1")
            assertNull(db.dispatcharrPendingBookingDao().getByRequestId(reqId), "matched pending row must be cleared")
            assertTrue(delegate2.pendingBookings.value.isEmpty())
            assertEquals(1, postCount.get(), "reconcile must adopt without sending a duplicate POST")

            // 3. Ambiguous server match transitions row to STATUS_AMBIGUOUS and refuses blind resubmit.
            val ambReqId = "db_disp-1_42_${startSec + 7200}_${endSec + 7200}_amb"
            db.dispatcharrPendingBookingDao().upsert(
                DispatcharrPendingBookingEntity(
                    requestId = ambReqId,
                    sourceId = "disp-1",
                    channelId = 42,
                    programTitle = "Doubleheader",
                    rawStartEpochSec = startSec + 7200,
                    rawEndEpochSec = endSec + 7200,
                    paddedStartEpochSec = startSec + 7200,
                    paddedEndEpochSec = endSec + 7200,
                    submittedAtEpochMs = nowMs,
                    status = DispatcharrPendingBookingEntity.STATUS_CHECKING,
                    destinationBindingKey = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com"),
                ),
            )
            recordingsJson.set(
                """[
                    {"id":81,"channel":42,"title":"Doubleheader","start_time":"${startSec + 7200}","end_time":"${endSec + 7200}","status":"scheduled"},
                    {"id":82,"channel":42,"title":"Doubleheader","start_time":"${startSec + 7200}","end_time":"${endSec + 7200}","status":"scheduled"}
                ]""",
            )
            delegate2.reconcilePendingBookings("disp-1")
            val ambRow = assertNotNull(db.dispatcharrPendingBookingDao().getByRequestId(ambReqId))
            assertEquals(DispatcharrPendingBookingEntity.STATUS_AMBIGUOUS, ambRow.status)
            assertEquals(listOf(ambReqId), delegate2.pendingBookings.value.map { it.requestId })

            // Explicit retry on ambiguous must NOT blindly POST.
            val retryErr = delegate2.retryPendingBooking(ambReqId)
            assertNotNull(retryErr)
            assertEquals(1, postCount.get(), "ambiguous retry must NEVER blindly resubmit POST")

            // Explicit user dismiss removes it cleanly.
            delegate2.dismissPendingBooking(ambReqId)
            assertNull(db.dispatcharrPendingBookingDao().getByRequestId(ambReqId))
            assertTrue(delegate2.pendingBookings.value.isEmpty())

            // 4. Definitive 4xx refusal (HTTP 422) marks STATUS_REFUSED and does NOT leave a stuck pending intent.
            recordingsJson.set("[]")
            mode.set("REFUSED_422")
            val refusedErr = delegate2.scheduleDispatcharrRecording(
                ch, "Refused Program", startMs + 14_400_000L, endMs + 14_400_000L, 0, 0,
            )
            assertNotNull(refusedErr)
            assertTrue(
                delegate2.pendingBookings.value.isEmpty(),
                "definitive 422 refusal must not leave a stuck pending booking",
            )
            val allSourceRows = db.dispatcharrPendingBookingDao().getForSource("disp-1")
            assertTrue(
                allSourceRows.any { it.status == DispatcharrPendingBookingEntity.STATUS_REFUSED },
                "definitive 422 refusal should record STATUS_REFUSED",
            )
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

    @Test
    fun d07AutoDvrUnconditionalRatingBackfillRunsEvenWhenLockedAndRulesEmpty() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("d07-backfill-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val nowMs = 1_796_500_000_000L
            val nowSec = nowMs / 1000L
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Guide",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-1",
                sourceId = "s1",
                streamRef = "https://example.invalid/1.ts",
                tvgId = "ch1",
                tvgIdLower = "ch1",
                title = "Drama HD",
                bucket = "Entertainment",
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "ch1",
                        startEpochSec = nowSec + 1800L,
                        endEpochSec = nowSec + 5400L,
                        title = "Late Drama",
                        contentRating = "TV-MA",
                    ),
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec-unrated",
                    channelId = "ch-1",
                    sourceId = "s1",
                    channelTitle = "Drama HD",
                    groupKey = "Entertainment",
                    feedKey = ch.canonicalKey,
                    title = "Late Drama",
                    startMs = (nowSec + 1800L) * 1000L,
                    endMs = (nowSec + 5400L) * 1000L,
                    status = Recording.SCHEDULED,
                    contentRating = "",
                ),
            )

            // Parental controls LOCKED and auto_dvr_rules EMPTY.
            val ui = FakeUi(
                MainUiState(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                    parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG"),
                ),
            )
            val delegate = AutoDvrDelegate(
                DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = StubDvrPlatform(),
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
                while (db.recordingDao().find("rec-unrated")?.contentRating.isNullOrBlank()) {
                    delay(15L)
                }
            }
            assertEquals(
                "TV-MA",
                db.recordingDao().find("rec-unrated")?.contentRating,
                "scheduled recording rating must backfill unconditionally even when locked & rules empty",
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

    @Test
    fun d02AndD07AutoDvrT01HoldExplanationsAndGuideShiftRetimeRespectingUserOverride() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("d07-retime-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        try {
            val nowMs = 1_796_500_000_000L
            val nowSec = nowMs / 1000L
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Guide",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                enabled = true,
            )
            val ch = ChannelEntity(
                channelId = "ch-1",
                sourceId = "s1",
                streamRef = "https://example.invalid/1.ts",
                tvgId = "ch1",
                tvgIdLower = "ch1",
                title = "News HD",
                bucket = "News",
            )
            val rule = AutoDvrRuleEntity(
                id = "rule-1",
                label = "Evening News",
                ruleType = AutoDvrRuleTypes.KEYWORD,
                matchQuery = "Evening News",
                channelId = "ch-1",
                prePaddingMinutes = 0,
                postPaddingMinutes = 0,
                enabled = true,
            )
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertBatch(listOf(ch))
            db.autoDvrRuleDao().upsert(rule)

            val origStartSec = nowSec + 3600L
            val origEndSec = nowSec + 7200L
            val shiftedStartSec = origStartSec + 1800L
            val shiftedEndSec = origEndSec + 1800L

            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "ch1",
                        startEpochSec = shiftedStartSec,
                        endEpochSec = shiftedEndSec,
                        title = "Evening News Special",
                        catchupId = "uid-evening-1",
                    ),
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec-retime",
                    channelId = "ch-1",
                    sourceId = "s1",
                    channelTitle = "News HD",
                    groupKey = "News",
                    feedKey = ch.canonicalKey,
                    title = "Evening News",
                    startMs = origStartSec * 1000L,
                    endMs = origEndSec * 1000L,
                    status = Recording.SCHEDULED,
                    autoRuleId = "rule-1",
                    programUid = "uid-evening-1",
                    userOverridden = false,
                ),
            )

            // 1. When source s1 has a T01-held guide feed, booking must NOT be retimed and explanation must report T01_GUIDE_HELD.
            val ui = FakeUi(
                MainUiState(
                    sources = listOf(src),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                    guideHealthBySource = mapOf(
                        "s1" to SourceGuideHealthEntry(sourceId = "s1", hasHeldGuideFeed = true),
                    ),
                ),
            )
            val rescheduled = CopyOnWriteArrayList<Recording>()
            val delegate = AutoDvrDelegate(
                ctx = DvrSharedContext(
                    scope = parent,
                    ui = ui,
                    host = StubDvrHost(),
                    platform = StubDvrPlatform(),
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
                rescheduleRetimedRecording = { rec -> rescheduled.add(rec) },
            )

            delegate.evaluateAutoDvrRules()
            withTimeout(5_000L) {
                while (delegate.ruleExplanations.value.none { it.reason == "T01_GUIDE_HELD" }) {
                    delay(15L)
                }
            }
            assertEquals(
                origStartSec * 1000L,
                db.recordingDao().find("rec-retime")?.startMs,
                "T01-held guide must NOT retime existing booking",
            )
            assertTrue(rescheduled.isEmpty(), "T01-held guide must NOT reschedule alarm")

            // 2. Clear T01 hold -> guide shift retimes DB row, calls rescheduleRetimedRecording, and publishes RETIMED explanation.
            ui.update { it.copy(guideHealthBySource = emptyMap()) }
            delegate.evaluateAutoDvrRules()
            withTimeout(5_000L) {
                while (db.recordingDao().find("rec-retime")?.startMs != shiftedStartSec * 1000L) {
                    delay(15L)
                }
            }
            val retimed = assertNotNull(db.recordingDao().find("rec-retime"))
            assertEquals(shiftedStartSec * 1000L, retimed.startMs)
            assertEquals(shiftedEndSec * 1000L, retimed.endMs)
            assertEquals("Evening News Special", retimed.title)
            assertEquals(1, rescheduled.size, "platform reschedule hook must run for retimed booking")
            assertTrue(
                delegate.ruleExplanations.value.any { it.kind == "RETIMED" && it.ruleId == "rule-1" },
                "ruleExplanations must record RETIMED decision",
            )

            // 3. Mark userOverridden = true, shift guide again -> MUST NOT overwrite user's override.
            db.recordingDao().markUserOverridden("rec-retime", true)
            db.epgProgramDao().deleteBySource("s1")
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "s1",
                        tvgIdLower = "ch1",
                        startEpochSec = shiftedStartSec + 1800L,
                        endEpochSec = shiftedEndSec + 1800L,
                        title = "Evening News Shifted Again",
                        catchupId = "uid-evening-1",
                    ),
                ),
            )
            val beforeOverrideJobs = parent.coroutineContext[Job]?.children?.toSet().orEmpty()
            delegate.evaluateAutoDvrRules()
            val overrideJobs = parent.coroutineContext[Job]?.children?.filter { it !in beforeOverrideJobs }.orEmpty()
            withTimeout(5_000L) {
                overrideJobs.forEach { it.join() }
            }
            assertEquals(
                shiftedStartSec * 1000L,
                db.recordingDao().find("rec-retime")?.startMs,
                "userOverridden booking must NEVER be overwritten by Auto-DVR retiming",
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

    @Test
    fun s06DeleteProfileClearsDeletedProfileChildTombstonesWhilePreservingProfileTombstone() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("s06-profile-main")
        val parent = CoroutineScope(SupervisorJob() + mainDisp)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        try {
            val defaultProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default")
            val deletedProfile = UserProfileEntity(id = "prof_del", name = "Guest")
            val keptProfile = UserProfileEntity(id = "prof_keep", name = "Family")
            db.userProfileDao().upsertAll(listOf(defaultProfile, deletedProfile, keptProfile))

            val prefs = InMemoryPreferencesStore()
            val seededTombstones = UserSyncTombstoneState(
                favoriteTombstones = mapOf(
                    "prof_del\u0000ch1" to 100L,
                    "prof_del|ch2" to 101L,
                    "prof_keep\u0000ch1" to 102L,
                ),
                favoriteUpdatedAt = mapOf("prof_del\u0000ch1" to 100L, "prof_keep\u0000ch1" to 102L),
                favoriteDeletionPublishedAt = mapOf("prof_del\u0000ch1" to 100L),
                progressTombstones = mapOf("prof_del\u0000recording:r1" to 200L, "prof_keep\u0000recording:r2" to 201L),
                progressDeletionPublishedAt = mapOf("prof_del\u0000recording:r1" to 200L),
                watchlistDeletionPublishedAt = mapOf("prof_del\u0000vod:m1" to 300L, "prof_keep\u0000vod:m2" to 301L),
                followedDeletionPublishedAt = mapOf("prof_del\u0000follow:f1" to 400L, "prof_keep\u0000follow:f2" to 401L),
                channelPrefTombstones = mapOf("ch-household" to 500L),
                profileTombstones = mapOf("prof_prior" to 50L),
            )
            prefs.edit(commit = true) {
                putString("user_sync_tombstones_v1", json.encodeToString(seededTombstones))
            }

            val ui = FakeUi(
                MainUiState(
                    activeProfile = defaultProfile,
                    profiles = listOf(defaultProfile, deletedProfile, keptProfile),
                ),
            )
            val profiles = ProfileController(
                parent = parent,
                ui = ui,
                prefs = prefs,
                parental = ParentalControls(prefs),
                dbProvider = { db },
                host = object : ProfileHost {
                    override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) = Unit
                    override fun onProfileMutated(profileId: String, deleted: Boolean) {
                        if (deleted) {
                            val cur = json.decodeFromString<UserSyncTombstoneState>(
                                prefs.getString("user_sync_tombstones_v1", "{}")!!,
                            )
                            val updated = cur.copy(profileTombstones = cur.profileTombstones + (profileId to 999L))
                            prefs.edit(commit = true) {
                                putString("user_sync_tombstones_v1", json.encodeToString(updated))
                            }
                        }
                    }
                },
                toasts = ToastController(parent, mainImmediate = mainDisp),
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
            )

            assertTrue(profiles.deleteProfile("prof_del"), "deleting non-default profile must succeed")

            val afterRaw = assertNotNull(prefs.getString("user_sync_tombstones_v1", null))
            val after = json.decodeFromString<UserSyncTombstoneState>(afterRaw)

            assertFalse("prof_del\u0000ch1" in after.favoriteTombstones)
            assertFalse("prof_del|ch2" in after.favoriteTombstones)
            assertFalse("prof_del\u0000ch1" in after.favoriteUpdatedAt)
            assertFalse("prof_del\u0000ch1" in after.favoriteDeletionPublishedAt)
            assertFalse("prof_del\u0000recording:r1" in after.progressTombstones)
            assertFalse("prof_del\u0000recording:r1" in after.progressDeletionPublishedAt)
            assertFalse("prof_del\u0000vod:m1" in after.watchlistDeletionPublishedAt)
            assertFalse("prof_del\u0000follow:f1" in after.followedDeletionPublishedAt)

            // Other profiles' child tombstones, household tombstones, and profileTombstones MUST remain intact.
            assertEquals(102L, after.favoriteTombstones["prof_keep\u0000ch1"])
            assertEquals(201L, after.progressTombstones["prof_keep\u0000recording:r2"])
            assertEquals(301L, after.watchlistDeletionPublishedAt["prof_keep\u0000vod:m2"])
            assertEquals(401L, after.followedDeletionPublishedAt["prof_keep\u0000follow:f2"])
            assertEquals(500L, after.channelPrefTombstones["ch-household"])
            assertEquals(999L, after.profileTombstones["prof_del"], "profile deletion tombstone itself must stay")
            assertEquals(50L, after.profileTombstones["prof_prior"])
        } finally {
            try {
                closeDatabaseAfterWork(scope = parent, db = db)
            } finally {
                mainDisp.close()
                mainExec.shutdownNow()
            }
        }
    }
}
