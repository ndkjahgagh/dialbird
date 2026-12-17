package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Domain-organized behavioral regression suite for LAN Companion security, D-52/D-46 scheduling,
 * atomic rollback, and hardening (`VP0-03`, `VP1-OPS-04`, `VP1-OPS-05`, `VP2-OPS-06`).
 */
class CompanionSecurityAndRollbackTest {

    @Test
    fun vp003CompanionStreamUrlFallbackEnforcesEnabledSourceOriginPolicyQuotaAndCaptureRevalidation() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp003-companion-").toFile()
        val clockMs = AtomicLong(20_000_000L)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
            nowMsProvider = { clockMs.get() },
        )
        try {
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-public",
                        name = "Public IPTV",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                        maxConnections = 1,
                    ),
                )
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-disabled",
                        name = "Disabled IPTV",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = false,
                        maxConnections = 2,
                    ),
                )
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-hdhr",
                        name = "Home HDHR",
                        sourceType = SourceType.HDHOMERUN.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                        maxConnections = 2,
                    ),
                )
            } finally {
                db.close()
            }
            seedSourceSecrets(paths, "src-public", SourceSecrets(playlistUrl = "https://iptv.example.com/playlist.m3u"))
            seedSourceSecrets(paths, "src-disabled", SourceSecrets(playlistUrl = "https://disabled.example.com/list.m3u"))
            seedSourceSecrets(paths, "src-hdhr", SourceSecrets(hdhomerunHost = "192.168.1.50"))
            seedCompanionOwner(paths)

            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            val start0 = clockMs.get() + 300_000L
            val end0 = start0 + 600_000L

            fun postSchedule(payload: String): Pair<Int, String> =
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp -> resp.code to (resp.body?.string().orEmpty()) }

            // 1. Unknown sourceId with streamUrl must fail closed (400) and never persist fallback.
            val (unknownCode, _) = postSchedule(
                """{"id":"vp003_unknown","channelId":"ch-x","sourceId":"nonexistent-src","title":"SSRF","startMs":$start0,"endMs":$end0,"streamUrl":"http://192.168.1.1/admin"}""",
            )
            assertEquals(400, unknownCode)
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, "vp003_unknown"))

            // 2. Disabled PlaylistSourceEntity must be rejected with 409 SOURCE_DISABLED.
            val (disabledCode, disabledBody) = postSchedule(
                """{"id":"vp003_disabled","channelId":"ch-d","sourceId":"src-disabled","title":"Disabled","startMs":$start0,"endMs":$end0,"streamUrl":"https://disabled.example.com/live/1.ts"}""",
            )
            assertEquals(409, disabledCode)
            assertEquals(
                DvrScheduleErrorReason.SOURCE_DISABLED.name,
                Json.parseToJsonElement(disabledBody).jsonObject["code"]?.jsonPrimitive?.content,
            )

            // 3. Enabled public source must reject private LAN, Tailscale/CGNAT, and foreign-origin streamUrl (403).
            for (badUrl in listOf(
                "http://192.168.1.1/secret",
                "http://100.64.0.10/internal",
                "http://nas.local/backup",
                "https://evil.example.com/live/1.ts",
                "http://iptv.example.com/live/1.ts", // scheme mismatch (http vs https)
            )) {
                val (code, _) = postSchedule(
                    """{"id":"vp003_bad","channelId":"ch-pub","sourceId":"src-public","title":"Bad","startMs":$start0,"endMs":$end0,"streamUrl":"$badUrl"}""",
                )
                assertEquals("Expected 403 for streamUrl=$badUrl", 403, code)
                assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, "vp003_bad"))
            }

            // 4. Matching-origin streamUrl on enabled public source succeeds (201) and stores authoritative sourceId.
            val (okCode, _) = postSchedule(
                """{"id":"vp003_ok_pub","channelId":"ch-pub-1","sourceId":"src-public","title":"Valid Public","startMs":$start0,"endMs":$end0,"streamUrl":"https://iptv.example.com/live/ch1.ts"}""",
            )
            assertEquals(201, okCode)
            val savedPub = WindowsRecordingStorage.readCompanionStreamFallback(paths, "vp003_ok_pub")
            assertNotNull(savedPub)
            assertEquals("src-public", savedPub!!.sourceId)

            // 5. Real provider quota (maxConnections=1 on src-public) blocks an overlapping 2nd schedule (409).
            val (quotaCode, quotaBody) = postSchedule(
                """{"id":"vp003_quota_2","channelId":"ch-pub-2","sourceId":"src-public","title":"Second Overlap","startMs":$start0,"endMs":$end0,"streamUrl":"https://iptv.example.com/live/ch2.ts"}""",
            )
            assertEquals(409, quotaCode)
            assertEquals(
                DvrScheduleErrorReason.CONNECTION_OVERLAP.name,
                Json.parseToJsonElement(quotaBody).jsonObject["code"]?.jsonPrimitive?.content,
            )

            // 6. HDHomeRun source allows its configured LAN host (port 5004) but rejects other LAN hosts.
            val (hdhrOtherCode, _) = postSchedule(
                """{"id":"vp003_hdhr_other","channelId":"ch-hd-bad","sourceId":"src-hdhr","title":"Other LAN","startMs":$start0,"endMs":$end0,"streamUrl":"http://192.168.1.99:5004/auto/v2.1"}""",
            )
            assertEquals(403, hdhrOtherCode)

            val (hdhrOkCode, _) = postSchedule(
                """{"id":"vp003_hdhr_ok","channelId":"ch-hd-1","sourceId":"src-hdhr","title":"HDHR OK","startMs":$start0,"endMs":$end0,"streamUrl":"http://192.168.1.50:5004/auto/v2.1"}""",
            )
            assertEquals(201, hdhrOkCode)

            // 7. Capture-time DvrStreamRequestResolver derives allowPrivateLan strictly from source policy
            //    and re-checks source enabled status!
            val resolver = DvrStreamRequestResolver(paths, allowLoopbackStreams = false)
            val creds = DesktopCredentialStore(paths.asDesktopPaths())
            val prefs = WindowsPreferencesStore(paths)
            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val pubRec = verifyDb.recordingDao().find("vp003_ok_pub")!!
                val pubResolved = resolver.resolveRequest(pubRec, verifyDb, creds, prefs) {}
                assertNotNull(pubResolved)
                assertFalse("Public source fallback must have allowPrivateLan=false", pubResolved!!.primary.allowPrivateLan)

                val hdhrRec = verifyDb.recordingDao().find("vp003_hdhr_ok")!!
                val hdhrResolved = resolver.resolveRequest(hdhrRec, verifyDb, creds, prefs) {}
                assertNotNull(hdhrResolved)
                assertTrue("HDHomeRun source fallback must derive allowPrivateLan=true", hdhrResolved!!.primary.allowPrivateLan)

                // Disable src-public after scheduling -> capture-time must fail closed with SOURCE_DISABLED!
                verifyDb.playlistSourceDao().upsert(
                    verifyDb.playlistSourceDao().getById("src-public")!!.copy(enabled = false),
                )
                try {
                    resolver.resolveRequest(pubRec, verifyDb, creds, prefs) {}
                    fail("Expected capture-time SOURCE_DISABLED rejection after source disabled")
                } catch (err: CaptureError) {
                    assertEquals(RecordingDetailCodes.SOURCE_DISABLED, err.detailCode)
                }
            } finally {
                verifyDb.close()
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp1Ops04And05CompanionUsesWindowBoundedTasksD46FallbackAndRestoresReplacedBySlotOnRollback() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp1ops04-05-").toFile()
        val clockMs = AtomicLong(30_000_000L)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()

        val windowCalls = CopyOnWriteArrayList<Triple<String, Long, Long>>()
        val failWindowSchedule = AtomicBoolean(false)
        val failRunTaskNow = AtomicBoolean(false)
        val launcherResult = AtomicBoolean(true)
        val launcherCalls = CopyOnWriteArrayList<String>()

        val fakeScheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String): String = "DVR_$recordingId"
            override fun logonRecoveryTaskName(): String = "DVR_Recovery"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> = Result.failure(AssertionError("Legacy unbounded scheduleRecordingTask must not be called!"))

            override fun scheduleRecordingWindowTask(
                recordingId: String,
                startEpochMs: Long,
                endEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> {
                windowCalls.add(Triple(recordingId, startEpochMs, endEpochMs))
                return if (failWindowSchedule.get()) {
                    Result.failure(IllegalStateException("Simulated window task failure"))
                } else {
                    Result.success(taskName)
                }
            }

            override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
            override fun runTaskNow(taskName: String): Result<Unit> =
                if (failRunTaskNow.get()) Result.failure(IllegalStateException("Simulated /Run refusal")) else Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = true
            override fun deleteTask(taskName: String): Boolean = true
        }

        val server = LanDvrCompanionServer(
            paths = paths,
            scheduler = fakeScheduler,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = true,
            nowMsProvider = { clockMs.get() },
            outOfProcessRecordingLauncher = { id ->
                launcherCalls.add(id)
                launcherResult.get()
            },
            dueStartGraceMs = 40L,
        )
        try {
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            val start0 = clockMs.get() + 600_000L
            val end0 = start0 + 1_200_000L
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "M3U",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                        maxConnections = 2,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-1",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/ch1.ts",
                            canonicalKey = "ch1_hd",
                            title = "Channel 1",
                        ),
                        ChannelEntity(
                            channelId = "ch-2",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/ch2.ts",
                            canonicalKey = "ch2_hd",
                            title = "Channel 2",
                        ),
                    ),
                )
                // Seed replaceable FAILED bySlot occupant with its own staged companion stream fallback.
                db.recordingDao().upsert(
                    Recording(
                        id = "old_failed_occupant",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Channel 1",
                        groupKey = "News",
                        feedKey = "ch1_hd",
                        title = "Old Failed",
                        startMs = start0,
                        endMs = end0,
                        status = Recording.FAILED,
                        detail = "",
                        detailCode = RecordingDetailCodes.STREAM_ERROR,
                    ),
                )
            } finally {
                db.close()
            }
            seedSourceSecrets(paths, "src-1", SourceSecrets(playlistUrl = "http://203.0.113.10/list.m3u"))
            WindowsRecordingStorage.saveCompanionStreamFallback(
                paths = paths,
                recordingId = "old_failed_occupant",
                streamUrl = "http://203.0.113.10/old.ts",
                userAgent = "OldUA",
                sourceId = "src-1",
            )
            seedCompanionOwner(paths)

            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            // 1. VP1-OPS-05: OS task failure rolls back created row AND restores replaced bySlot row + fallback!
            failWindowSchedule.set(true)
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(
                        """{"id":"new_rec_rollback","channelId":"ch-1","sourceId":"src-1","title":"New Show","startMs":$start0,"endMs":$end0}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(500, resp.code) }

            val dbAfterRollback = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                assertNull(dbAfterRollback.recordingDao().find("new_rec_rollback"))
                val restored = dbAfterRollback.recordingDao().find("old_failed_occupant")
                assertNotNull("Replaced bySlot FAILED row must be restored on rollback", restored)
                assertEquals(Recording.FAILED, restored!!.status)
            } finally {
                dbAfterRollback.close()
            }
            val restoredFallback = WindowsRecordingStorage.readCompanionStreamFallback(paths, "old_failed_occupant")
            assertNotNull("Replaced bySlot companion stream fallback must survive rollback", restoredFallback)
            assertEquals("http://203.0.113.10/old.ts", restoredFallback!!.streamUrl)

            // 2. VP1-OPS-04: Successful future schedule calls scheduleRecordingWindowTask with exact endEpochMs!
            failWindowSchedule.set(false)
            windowCalls.clear()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(
                        """{"id":"rec_window_ok","channelId":"ch-1","sourceId":"src-1","title":"Window Show","startMs":$start0,"endMs":$end0}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(201, resp.code) }
            assertTrue(
                "Expected scheduleRecordingWindowTask with endEpochMs=$end0, got $windowCalls",
                windowCalls.any { it.first == "rec_window_ok" && it.second == start0 && it.third == end0 },
            )
            // After success, the replaced occupant's fallback file is cleaned up.
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, "old_failed_occupant"))

            // 3. VP1-OPS-04: Immediate recording where runTaskNow fails falls back to outOfProcessRecordingLauncher (D-46).
            failRunTaskNow.set(true)
            launcherResult.set(true)
            launcherCalls.clear()
            val immStart = clockMs.get() + 1_000L
            val immEnd = immStart + 300_000L
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(
                        """{"id":"rec_imm_d46_ok","channelId":"ch-1","sourceId":"src-1","title":"Immediate Fallback","startMs":$immStart,"endMs":$immEnd}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(201, resp.code) }
            assertEquals(listOf("rec_imm_d46_ok"), launcherCalls)

            // 4b. H05: Unmatched channel with no fallback streamUrl must be rejected with 409 Conflict before DB writes.
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(
                        """{"id":"rec_unmatched_h05","channelId":"ch-unmatched","sourceId":"src-1","title":"Unmatched","startMs":$start0,"endMs":$end0}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(409, resp.code) }

            // 4. VP1-OPS-04: Immediate recording where BOTH runTaskNow AND direct launcher fail rolls back -> 500!
            launcherResult.set(false)
            val immStart2 = clockMs.get() + 2_000L
            val immEnd2 = immStart2 + 300_000L
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(
                        """{"id":"rec_imm_d46_fail","channelId":"ch-2","sourceId":"src-1","title":"Immediate Fail","startMs":$immStart2,"endMs":$immEnd2}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(500, resp.code) }
            val dbAfterImmFail = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                assertNull(
                    "Immediate-start failure must roll back newly inserted row",
                    dbAfterImmFail.recordingDao().find("rec_imm_d46_fail"),
                )
            } finally {
                dbAfterImmFail.close()
            }

            // 5. VP1-OPS-05: DvrSchedulePlanner.withScheduleInProgress gates findDueScheduledIds from claiming mid-registration rows.
            val dbGate = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val nowReal = System.currentTimeMillis()
                dbGate.recordingDao().upsert(
                    Recording(
                        id = "rec_in_progress_gate",
                        channelId = "ch-gate",
                        sourceId = "src-1",
                        channelTitle = "Gate Ch",
                        groupKey = "News",
                        feedKey = "gate",
                        title = "In Progress Gate",
                        startMs = nowReal - 1_000L,
                        endMs = nowReal + 120_000L,
                        status = Recording.SCHEDULED,
                    ),
                )
                val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
                DvrSchedulePlanner.withScheduleInProgress("rec_in_progress_gate") {
                    assertFalse(
                        "findDueScheduledIds must not return row while schedule registration is in progress",
                        "rec_in_progress_gate" in executor.findDueScheduledIds(dbOverride = dbGate),
                    )
                }
                assertTrue(
                    "findDueScheduledIds must return due row once schedule registration finishes",
                    "rec_in_progress_gate" in executor.findDueScheduledIds(dbOverride = dbGate),
                )
            } finally {
                dbGate.close()
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops06EnforcesSingleAuthPassGlobalDvrModuleGateAndBoundedPairAttemptsMap() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops06-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        )
        try {
            // 1. Single-pass auth check in CompanionHttpCodec (zero double vault decryption).
            val authChecks = AtomicInteger(0)
            val rawReq = "GET /api/dvr/status HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer tok\r\n\r\n"
            val parsed = CompanionHttpCodec.readHttpRequest(
                input = BufferedInputStream(ByteArrayInputStream(rawReq.toByteArray(Charsets.ISO_8859_1))),
                isModuleEnabled = { true },
                checkAuthorized = {
                    authChecks.incrementAndGet()
                    true
                },
            )
            assertTrue(parsed is CompanionParseResult.Ok)
            assertTrue((parsed as CompanionParseResult.Ok).request.authorized)
            assertEquals("checkAuthorized must run exactly once per authenticated request", 1, authChecks.get())

            // 2. Bounded pairAttemptsByIp map under distributed failures within the 300s lockout window.
            val tlsStore = WindowsTlsKeyStore(paths.asDesktopPaths())
            val limiter = CompanionAuthLimiter(
                tlsKeyStore = tlsStore,
                json = Json { ignoreUnknownKeys = true },
                nowMsProvider = { 10_000L },
                serverFingerprintProvider = { "FP" },
                maxTrackedIps = 16,
            )
            for (i in 1..40) {
                repeat(CompanionAuthLimiter.MAX_PAIR_FAILURES) {
                    limiter.recordPairFailure("192.168.1.$i", 10_000L + i)
                }
            }
            assertTrue(
                "pairAttemptsByIp size (${limiter.trackedIpCount()}) must stay <= maxTrackedIps (16)",
                limiter.trackedIpCount() <= 16,
            )

            // 3. DVR module disabled dynamically blocks ALL companion routes with 403 (not only /schedule).
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val recDir = paths.dvrRecordingDir("rec_gate_1").apply { mkdirs() }
                File(recDir, "part-000.ts").writeBytes(ByteArray(376) { idx -> if (idx % 188 == 0) 0x47 else 0x22 })
                db.recordingDao().upsert(
                    Recording(
                        id = "rec_gate_1",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Ch 1",
                        groupKey = "News",
                        feedKey = "ch1",
                        title = "Gate Recording",
                        startMs = 1_000L,
                        endMs = 2_000L,
                        status = Recording.COMPLETE,
                    ),
                )
            } finally {
                db.close()
            }
            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            prefs.edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false) }

            val blockedRequests = listOf(
                Request.Builder().url("$base/api/dvr/probe").get().build(),
                Request.Builder().url("$base/api/dvr/pair").post("""{"label":"X","pairSecret":"y"}""".toRequestBody("application/json".toMediaType())).build(),
                Request.Builder().url("$base/api/dvr/status").header("Authorization", "Bearer $bearer").get().build(),
                Request.Builder().url("$base/api/dvr/recordings").header("Authorization", "Bearer $bearer").get().build(),
                Request.Builder().url("$base/api/dvr/recordings/rec_gate_1/stream").header("Authorization", "Bearer $bearer").get().build(),
                Request.Builder().url("$base/api/dvr/recordings/rec_gate_1/cancel").header("Authorization", "Bearer $bearer").post(ByteArray(0).toRequestBody(null)).build(),
                Request.Builder().url("$base/api/dvr/recordings/rec_gate_1").header("Authorization", "Bearer $bearer").delete().build(),
            )
            for (req in blockedRequests) {
                client.newCall(req).execute().use { resp ->
                    assertEquals("Expected 403 when DVR module disabled for ${req.method} ${req.url.encodedPath}", 403, resp.code)
                }
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }
}
