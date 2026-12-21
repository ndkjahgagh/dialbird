package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.vm.core.DvrScheduleUnavailableException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Domain-organized regression tests covering DVR agent shutdown, scheduler rollback, executor
 * capture failover/window refresh, lock detection, mDNS rate limiting, systemd orphan cleanup,
 * and vault content-hash change detection (`VP1-OPS-03`, `VP1-OPS-06`, `VP2-OPS-01..05`,
 * `VP2-OPS-07`, `VP2-OPS-08`, `VP2-OPS-11`).
 */
class DvrExecutorAndSchedulerRegressionTest {

    @Test
    fun timedOutRecoveryAndCaptureRetainDatabaseUntilBothFinishAndRequestRecovery() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-daemon-recovery-").toFile()
        val marker = dir.resolve("daemon/recovery.pending")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val releaseRecovery = CompletableDeferred<Unit>()
        val releaseCapture = CompletableDeferred<Unit>()
        fun finalizer(gate: CompletableDeferred<Unit>) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { gate.await() }
            }
        }
        val recovery = finalizer(releaseRecovery)
        val capture = finalizer(releaseCapture)
        try {
            val unfinished = DvrAgentRunner.stopActiveCapturesAndDrainJobs(
                stopCaptures = {},
                recoverJob = recovery,
                activeJobsProvider = { if (capture.isActive) listOf(capture) else emptyList() },
                cancelScope = { scope.cancel() },
                graceBeforeCancelMs = 10,
                graceAfterCancelMs = 10,
            )
            assertEquals(setOf(recovery, capture), unfinished.toSet())
            val closes = AtomicLong()
            DvrAgentRunner.finishDaemonShutdown(unfinished, marker) { closes.incrementAndGet() }
            assertTrue(marker.isFile)
            releaseCapture.complete(Unit)
            capture.join()
            assertEquals(0L, closes.get())
            releaseRecovery.complete(Unit)
            recovery.join()
            assertEquals(1L, closes.get())

            val cancelled = runCatching {
                DvrAgentRunner.recoverDaemonSession(marker) { throw kotlinx.coroutines.CancellationException() }
            }
            assertTrue(cancelled.isFailure)
            assertTrue(marker.isFile)
            DvrAgentRunner.recoverDaemonSession(marker) {}
            assertFalse(marker.exists())
        } finally {
            releaseCapture.complete(Unit)
            releaseRecovery.complete(Unit)
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun vp1Ops03StopActiveCapturesAndDrainJobsStopsBeforeJoiningAndAllowsFinalization() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stopTriggered = AtomicBoolean(false)
        val finalizedBeforeScopeCancel = AtomicBoolean(false)
        val scopeCancelled = AtomicBoolean(false)
        val activeJob = scope.launch {
            try {
                while (!stopTriggered.get()) {
                    delay(20L)
                }
            } finally {
                withContext(NonCancellable) {
                    delay(40L)
                    finalizedBeforeScopeCancel.set(!scopeCancelled.get())
                }
            }
        }
        DvrAgentRunner.stopActiveCapturesAndDrainJobs(
            stopCaptures = { stopTriggered.set(true) },
            recoverJob = null,
            activeJobsProvider = { listOf(activeJob) },
            cancelScope = {
                scopeCancelled.set(true)
                scope.cancel()
            },
            graceBeforeCancelMs = 2_000L,
            graceAfterCancelMs = 500L,
        )
        assertTrue("stopCaptures must be called on daemon teardown", stopTriggered.get())
        assertTrue("Active job finalizer must finish cleanly before scope cancel / DB close", finalizedBeforeScopeCancel.get())
        assertTrue("Active job must be completed after drain", activeJob.isCompleted)
    }

    @Test
    fun vp1Ops06SchedulerRollbackProtectsActivePriorAndRollsBackTrimsOnImmediateStartFailure() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp1ops06-sched-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = InMemoryPreferencesStore().apply {
            edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true) }
        }
        val creds = DesktopCredentialStore(paths.asDesktopPaths())
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "M3U",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                    maxConnections = 1,
                ),
            )

            // Part A: OS task registration failure when prior != null must NOT clobber a row that became ACTIVE.
            val now = System.currentTimeMillis()
            val priorRow = Recording(
                id = "rec_prior_active",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Ch 1",
                groupKey = "News",
                feedKey = "ch1",
                title = "Prior Show",
                startMs = now + 300_000L,
                endMs = now + 900_000L,
                status = Recording.SCHEDULED,
            )
            db.recordingDao().upsert(priorRow)

            val racingScheduler = object : DesktopDvrScheduler {
                override fun recordingTaskName(recordingId: String, prefix: String): String = "DVR_$recordingId"
                override fun logonRecoveryTaskName(): String = "DVR_Recovery"
                override fun scheduleRecordingTask(
                    recordingId: String,
                    startEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> = Result.failure(IllegalStateException("fail"))

                override fun scheduleRecordingWindowTask(
                    recordingId: String,
                    startEpochMs: Long,
                    endEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> {
                    // Simulate another process claiming the row ACTIVE right before scheduler fails.
                    runBlocking {
                        db.recordingDao().transitionWithCode(
                            id = recordingId,
                            expected = Recording.SCHEDULED,
                            next = Recording.ACTIVE,
                            detail = "",
                            detailCode = RecordingDetailCodes.ACTIVE,
                        )
                    }
                    return Result.failure(IllegalStateException("Simulated OS task failure"))
                }

                override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
                override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
                override fun queryTaskExists(taskName: String): Boolean = true
                override fun deleteTask(taskName: String): Boolean = true
            }

            val schedA = WindowsRecordingScheduler(
                paths = paths,
                prefs = prefs,
                smbSecretStore = creds,
                dbProvider = { db },
                scheduler = racingScheduler,
                registerWindowsTasks = true,
            )
            try {
                try {
                    schedA.scheduleRecording(priorRow.copy(endMs = now + 1_200_000L), 0, 0)
                    fail("Expected DvrScheduleUnavailableException on OS scheduler failure")
                } catch (_: DvrScheduleUnavailableException) {
                    // expected
                }
                assertEquals(
                    "Rollback must NOT overwrite concurrently claimed ACTIVE row with stale prior SCHEDULED row",
                    Recording.ACTIVE,
                    db.recordingDao().find("rec_prior_active")!!.status,
                )
            } finally {
                schedA.close()
            }

            // Part B: Immediate-start failure rolls back trimmed neighbor, trim-deleted neighbor, and re-arms victim task!
            val neighborStart = now + 60_000L
            val neighborEnd = now + 600_000L
            val trimVictim = Recording(
                id = "rec_trim_victim",
                channelId = "ch-2",
                sourceId = "src-1",
                channelTitle = "Ch 2",
                groupKey = "News",
                feedKey = "ch2",
                title = "Trim Victim",
                startMs = neighborStart,
                endMs = neighborEnd,
                prePaddingMinutes = 5,
                postPaddingMinutes = 5,
                status = Recording.SCHEDULED,
            )
            val deleteVictim = Recording(
                id = "rec_delete_victim",
                channelId = "ch-3",
                sourceId = "src-1",
                channelTitle = "Ch 3",
                groupKey = "News",
                feedKey = "ch3",
                title = "Delete Victim",
                startMs = now + 10_000L,
                endMs = now + 30_000L,
                status = Recording.SCHEDULED,
            )
            db.recordingDao().upsert(trimVictim)
            db.recordingDao().upsert(deleteVictim)

            val scheduledWindowRecords = CopyOnWriteArrayList<Triple<String, Long, Long>>()
            val deletedTasks = CopyOnWriteArrayList<String>()
            val failImmediateStartScheduler = object : DesktopDvrScheduler {
                override fun recordingTaskName(recordingId: String, prefix: String): String = "DVR_$recordingId"
                override fun logonRecoveryTaskName(): String = "DVR_Recovery"
                override fun scheduleRecordingTask(
                    recordingId: String,
                    startEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> = Result.success(taskName)

                override fun scheduleRecordingWindowTask(
                    recordingId: String,
                    startEpochMs: Long,
                    endEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> {
                    scheduledWindowRecords.add(Triple(recordingId, startEpochMs, endEpochMs))
                    return Result.success(taskName)
                }

                override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
                override fun runTaskNow(taskName: String): Result<Unit> =
                    Result.failure(IllegalStateException("Simulated /Run refusal"))
                override fun queryTaskExists(taskName: String): Boolean = true
                override fun deleteTask(taskName: String): Boolean {
                    deletedTasks.add(taskName)
                    return true
                }
            }

            val schedB = WindowsRecordingScheduler(
                paths = paths,
                prefs = prefs,
                smbSecretStore = creds,
                dbProvider = { db },
                scheduler = failImmediateStartScheduler,
                registerWindowsTasks = true,
                outOfProcessRecordingLauncher = { false },
                dueStartGraceMs = 40L,
            )
            try {
                val immediateRec = Recording(
                    id = "rec_imm_trim_fail",
                    channelId = "ch-4",
                    sourceId = "src-1",
                    channelTitle = "Ch 4",
                    groupKey = "News",
                    feedKey = "ch4",
                    title = "Immediate Trimmer",
                    startMs = now + 500L,
                    endMs = now + 180_000L,
                    status = Recording.SCHEDULED,
                )
                val trims = listOf(
                    ScheduledWindowTrim(
                        recordingId = trimVictim.id,
                        startMs = now + 180_000L,
                        endMs = neighborEnd,
                        trimStart = true,
                        trimEnd = false,
                        prePaddingMinutes = 0,
                        postPaddingMinutes = 5,
                    ),
                    ScheduledWindowTrim(
                        recordingId = deleteVictim.id,
                        startMs = now + 40_000L,
                        endMs = now + 30_000L, // effEnd <= effStart -> deleted during tx
                        trimStart = true,
                        trimEnd = false,
                        prePaddingMinutes = 0,
                        postPaddingMinutes = 0,
                    ),
                )
                try {
                    schedB.scheduleAutoDvrRecording(immediateRec, 0, 0, trims)
                    fail("Expected immediate-start failure to throw DvrScheduleUnavailableException")
                } catch (_: DvrScheduleUnavailableException) {
                    // expected
                }

                // Both victim rows must be fully restored and victim task re-armed to original startMs!
                val restoredTrim = db.recordingDao().find(trimVictim.id)!!
                assertEquals("Trimmed victim startMs must be restored", neighborStart, restoredTrim.startMs)
                assertEquals("Trimmed victim prePadding must be restored", 5, restoredTrim.prePaddingMinutes)

                val restoredDel = db.recordingDao().find(deleteVictim.id)
                assertNotNull("Trim-deleted victim row must be restored", restoredDel)
                assertEquals(Recording.SCHEDULED, restoredDel!!.status)

                assertTrue(
                    "Victim task must be re-armed with original startMs=$neighborStart",
                    scheduledWindowRecords.any { it.first == trimVictim.id && it.second == neighborStart && it.third == neighborEnd },
                )
                assertTrue(
                    "Failed immediate recording's OS task must be deleted",
                    "DVR_rec_imm_trim_fail" in deletedTasks,
                )
            } finally {
                schedB.close()
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops01MissedWindowInterruptedResumedReturnsPartialSuccessResult() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops01-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val recId = "rec_interrupted_missed"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val mediaSize = 188 * 400 // >= MIN_VALID_TS_BYTES
            File(recDir, "part-000.ts").writeBytes(ByteArray(mediaSize) { idx -> if (idx % 188 == 0) 0x47 else 0x55 })
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording(
                    id = recId,
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "Ch 1",
                    groupKey = "News",
                    feedKey = "ch1",
                    title = "Resumed After End",
                    startMs = now - 600_000L,
                    endMs = now - 60_000L, // already ended
                    status = Recording.SCHEDULED,
                    detail = "",
                    detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
                    safDocumentUri = recDir.toURI().toString(),
                ),
            )
            val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            val res = executor.executeRecording(recId, showToast = false, dbOverride = db)
            assertTrue("Expected success=true when prior media preserved as PARTIAL, got $res", res.success)
            assertEquals(Recording.PARTIAL, res.finalStatus)
            assertTrue("Expected capturedBytes >= $mediaSize, got ${res.capturedBytes}", res.capturedBytes >= mediaSize)
            assertEquals(Recording.PARTIAL, db.recordingDao().find(recId)!!.status)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops02And03StorageFallbackIsReachableAndRecordedOnInitialNasOpenFailure() = runBlocking {
        // Direct unit verification of classifyCaptureOutcome (`VP2-OPS-02`):
        val (status, detailCode, diag) = WindowsDvrExecutor.classifyCaptureOutcome(
            hasMedia = true,
            captureError = null,
            stoppedByUser = false,
            wasCancelled = false,
            captureNote = "",
            storageFallback = "NAS unavailable: IOException",
            resumed = false,
        )
        assertEquals(Recording.COMPLETE, status)
        assertEquals(RecordingDetailCodes.STORAGE_FALLBACK, detailCode)
        assertEquals("NAS unavailable: IOException", diag)

        // End-to-end initial SMB NAS open failure fallback (`VP2-OPS-03` + `VP2-OPS-02`):
        val tempDir = Files.createTempDirectory("dialbird-vp2ops03-nas-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val tsBlock = ByteArray(188 * 128) { idx -> if (idx % 188 == 0) 0x47 else 0x33 }
        server.createContext("/live.ts") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, 0)
            runCatching {
                ex.responseBody.use { out ->
                    repeat(60) {
                        out.write(tsBlock)
                        out.flush()
                        Thread.sleep(100L)
                    }
                }
            }
        }
        server.start()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            // Configure an unreachable SMB NAS so initial SmbRecordingStorage.openRecordingOutputStream fails fast.
            val creds = DesktopCredentialStore(paths.asDesktopPaths())
            creds.setSmbDvrConfig(
                SmbDvrConfig(
                    enabled = true,
                    host = "127.0.0.1",
                    share = "dvr",
                    subdir = "Dialbird",
                    username = "guest",
                    password = "",
                ),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-local",
                    name = "Local",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-nas",
                        sourceId = "src-local",
                        streamRef = "http://127.0.0.1:${server.address.port}/live.ts",
                        canonicalKey = "nas_ch",
                        title = "NAS Fallback Ch",
                    ),
                ),
            )
            val now = System.currentTimeMillis()
            val recId = "rec_nas_init_fallback"
            db.recordingDao().upsert(
                Recording(
                    id = recId,
                    channelId = "ch-nas",
                    sourceId = "src-local",
                    channelTitle = "NAS Fallback Ch",
                    groupKey = "News",
                    feedKey = "nas_ch",
                    title = "NAS Fallback Show",
                    startMs = now - 500L,
                    endMs = now + 4_500L,
                    status = Recording.SCHEDULED,
                ),
            )
            val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            val res = executor.executeRecording(recId, showToast = false, dbOverride = db)
            assertTrue("Expected capture to succeed via local fallback, got $res", res.success)
            assertEquals(Recording.COMPLETE, res.finalStatus)
            val saved = db.recordingDao().find(recId)!!
            assertEquals(Recording.COMPLETE, saved.status)
            assertEquals(
                "Initial NAS open failure must record STORAGE_FALLBACK detailCode",
                RecordingDetailCodes.STORAGE_FALLBACK,
                saved.detailCode,
            )
        } finally {
            server.stop(0)
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops04PreStartWaitLoopObservesLiveRefreshedStartMsTrim() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops04-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val firstHttpHitMs = AtomicLong(0L)
        val tsBlock = ByteArray(188 * 128) { idx -> if (idx % 188 == 0) 0x47 else 0x21 }
        server.createContext("/trim.ts") { ex ->
            firstHttpHitMs.compareAndSet(0L, System.currentTimeMillis())
            ex.responseHeaders.add("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, 0)
            runCatching {
                ex.responseBody.use { out ->
                    repeat(60) {
                        out.write(tsBlock)
                        out.flush()
                        Thread.sleep(100L)
                    }
                }
            }
        }
        server.start()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-trim",
                    name = "Local",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-trim",
                        sourceId = "src-trim",
                        streamRef = "http://127.0.0.1:${server.address.port}/trim.ts",
                        canonicalKey = "trim_ch",
                        title = "Trim Ch",
                    ),
                ),
            )
            val t0 = System.currentTimeMillis()
            // Must exceed the executor's 500 ms pre-connect lead so executeRecording enters the pre-start wait loop.
            val initialStart = t0 + 1_100L
            val pushedStart = t0 + 2_400L
            val endMs = t0 + 3_500L
            val recId = "rec_live_trim_wait"
            db.recordingDao().upsert(
                Recording(
                    id = recId,
                    channelId = "ch-trim",
                    sourceId = "src-trim",
                    channelTitle = "Trim Ch",
                    groupKey = "News",
                    feedKey = "trim_ch",
                    title = "Trimmed Before Start",
                    startMs = initialStart,
                    endMs = endMs,
                    status = Recording.SCHEDULED,
                ),
            )
            // Push startMs later while executor is sleeping inside its pre-start wait loop.
            val updater = launch(Dispatchers.IO) {
                delay(200L)
                db.recordingDao().updateScheduledWindow(recId, pushedStart, endMs, 0, 0)
            }
            val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            val res = executor.executeRecording(recId, showToast = false, dbOverride = db)
            updater.join()
            assertTrue("Expected capture to succeed after waiting for trimmed startMs, got $res", res.success)
            // Executor wakes within its 500 ms pre-connect lead of refreshed pushedStart (not stale initialStart).
            assertTrue(
                "Capture must wait for refreshed pushedStart ($pushedStart - 550ms lead), not initialStart ($initialStart); hit=${firstHttpHitMs.get()}",
                firstHttpHitMs.get() >= pushedStart - 550L,
            )
        } finally {
            server.stop(0)
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops05HasRunningDvrCapturesDetectsStandaloneWorkerRecordingLock() {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops05-lock-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            assertFalse(DvrAgentRunner.hasRunningDvrCaptures(paths, emptySet()))
            val lock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, "standalone_worker_1")
            assertNotNull(lock)
            lock!!.use {
                assertTrue(
                    "hasRunningDvrCaptures must return true while standalone --record lock is held",
                    DvrAgentRunner.hasRunningDvrCaptures(paths, emptySet()),
                )
            }
            assertFalse(
                "hasRunningDvrCaptures must return false after standalone --record lock is released",
                DvrAgentRunner.hasRunningDvrCaptures(paths, emptySet()),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops07MdnsResponseRateLimiterEnforcesRfc6762MulticastAndUnicastIntervals() {
        val advertiser = MdnsCompanionAdvertiser(
            servicePort = 44789,
            fingerprint = "AABBCCDD",
            instanceName = "Dialbird-RateTest",
            hostLabel = "ratetest",
        )
        // Multicast: 1s minimum interval
        assertTrue(advertiser.shouldAllowResponse(isUnicast = false, peerKey = "192.168.1.20", nowMs = 10_000L))
        assertFalse(advertiser.shouldAllowResponse(isUnicast = false, peerKey = "192.168.1.21", nowMs = 10_500L))
        assertTrue(advertiser.shouldAllowResponse(isUnicast = false, peerKey = "192.168.1.21", nowMs = 11_000L))

        // Unicast: 1s per-peer + 200ms global
        assertTrue(advertiser.shouldAllowResponse(isUnicast = true, peerKey = "192.168.1.30", nowMs = 20_000L))
        assertFalse("Global unicast throttle (<200ms)", advertiser.shouldAllowResponse(isUnicast = true, peerKey = "192.168.1.31", nowMs = 20_100L))
        assertTrue("Different peer allowed after 200ms", advertiser.shouldAllowResponse(isUnicast = true, peerKey = "192.168.1.31", nowMs = 20_250L))
        assertFalse("Same peer throttled within 1s", advertiser.shouldAllowResponse(isUnicast = true, peerKey = "192.168.1.30", nowMs = 20_800L))
        assertTrue("Same peer allowed after 1s", advertiser.shouldAllowResponse(isUnicast = true, peerKey = "192.168.1.30", nowMs = 21_050L))
    }

    @Test
    fun vp2Ops08LinuxSystemdDeleteOrphanedTriggerDeletesServiceAndTimerAndDiscoversOrphanServices() {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops08-systemd-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val unitDir = File(tempDir, "units").apply { mkdirs() }
            val commands = ArrayList<List<String>>()
            val scheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = unitDir,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    when {
                        "is-active" in cmd -> Result.failure(IllegalStateException("inactive"))
                        "list-units" in cmd -> Result.success("")
                        else -> Result.success("OK")
                    }
                },
            )
            val taskName = scheduler.recordingTaskName("orphan_svc_1")
            val timerFile = scheduler.timerUnitFile(taskName).apply { writeText("[Timer]\n") }
            val serviceFile = scheduler.serviceUnitFile(taskName).apply { writeText("[Service]\n") }

            // Also seed a service-only leftover from an older build (timer already deleted).
            val leftoverName = scheduler.recordingTaskName("orphan_svc_only_2")
            val leftoverService = scheduler.serviceUnitFile(leftoverName).apply { writeText("[Service]\n") }

            val discovered = scheduler.listScheduledRecordingIds()
            assertTrue("Expected orphan_svc_1 discovered", "orphan_svc_1" in discovered)
            assertTrue("Expected service-only orphan_svc_only_2 discovered", "orphan_svc_only_2" in discovered)

            assertTrue(scheduler.deleteOrphanedTrigger("orphan_svc_1"))
            assertFalse("Orphan .timer must be deleted", timerFile.exists())
            assertFalse("Orphan .service must also be deleted (VP2-OPS-08)", serviceFile.exists())

            assertTrue(scheduler.deleteOrphanedTrigger("orphan_svc_only_2"))
            assertFalse("Service-only orphan .service must be deleted", leftoverService.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vp2Ops11AgentSecretsFileStampDetectsSameSecondEqualLengthEdits() {
        val tempDir = Files.createTempDirectory("dialbird-vp2ops11-stamp-").toFile()
        try {
            val vaultFile = File(tempDir, "secrets.vault")
            val fixedTime = 1_700_000_000_000L
            vaultFile.writeText("secret-payload-AAAA", Charsets.UTF_8)
            assertTrue(vaultFile.setLastModified(fixedTime))
            val stampA = AgentConfiguredSecretsRegistrar.fileStamp(vaultFile)
            assertNotNull(stampA)

            // Same length, forced to identical lastModified timestamp -> SHA-256 content hash must differ!
            vaultFile.writeText("secret-payload-BBBB", Charsets.UTF_8)
            assertTrue(vaultFile.setLastModified(fixedTime))
            val stampB = AgentConfiguredSecretsRegistrar.fileStamp(vaultFile)
            assertNotNull(stampB)
            assertEquals(stampA!!.length, stampB!!.length)
            assertEquals(stampA.lastModifiedMs, stampB.lastModifiedMs)
            assertNotEquals("Same-second equal-length vault edit must produce a distinct stamp", stampA, stampB)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
