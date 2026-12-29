package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.DvrScheduleFailure
import com.dialbird.app.vm.core.DvrScheduleRejectedException
import com.dialbird.app.vm.core.DvrScheduleUnavailableException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** b5b: desktop DVR scheduler / agent fixes D-21, D-22, D-24, D-45, D-46, D-47, D-52. */
class V343DvrSchedulerRecoveryTest {

    private suspend fun captureUntilWritten(
        id: String,
        paths: WindowsPlatformPaths,
        db: DialbirdDatabase,
        scheduler: DesktopDvrScheduler,
        target: File,
    ) = coroutineScope {
        val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
        val result = async(kotlinx.coroutines.Dispatchers.IO) {
            executor.executeRecording(id, showToast = false, scheduler = scheduler, dbOverride = db)
        }
        withTimeout(20_000L) {
            while (!result.isCompleted && target.length() < Recording.MIN_VALID_TS_BYTES) delay(40L)
        }
        if (!result.isCompleted) executor.stopRecordingCapture(id)
        result.await()
    }

    private fun withPaths(prefix: String, block: suspend (WindowsPlatformPaths, DialbirdDatabase) -> Unit) = runBlocking {
        val tempDir = Files.createTempDirectory(prefix).toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            block(paths, db)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    private fun rec(
        id: String,
        status: String,
        startMs: Long,
        endMs: Long,
        channelId: String = "ch-1",
        detailCode: String? = null,
    ) = Recording(
        id = id,
        channelId = channelId,
        sourceId = "src-1",
        channelTitle = "News",
        groupKey = "News",
        feedKey = "news",
        title = "Evening News",
        startMs = startMs,
        endMs = endMs,
        status = status,
        detailCode = detailCode,
    )

    private fun source(id: String = "src-1", maxConnections: Int = 2) = PlaylistSourceEntity(
        id = id,
        name = "Test",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        maxConnections = maxConnections,
        enabled = true,
    )

    private fun readUtf16Xml(file: File): String {
        val bytes = file.readBytes()
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    }

    // ---- D-52 --------------------------------------------------------------------------------------------------

    @Test
    fun taskExecutionTimeLimitIsSizedToTheRecordingWindowInsteadOfTwelveHours() = withPaths("dialbird-d52-") { paths, _ ->
        val xmls = ArrayList<String>()
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { cmd ->
            if (cmd.contains("/Create")) xmls += readUtf16Xml(File(cmd[cmd.indexOf("/XML") + 1]))
            Result.success("OK")
        })
        val start = System.currentTimeMillis() + 3_600_000L
        // 720 min manual recording + 120 min post padding = 840 min window (previously hard-killed at 12 h).
        assertTrue(scheduler.scheduleRecordingWindowTask("rec_long", start, start + 840L * 60_000L).isSuccess)
        assertTrue(scheduler.scheduleRecordingTask("rec_unknown_end", start).isSuccess)
        assertTrue(scheduler.registerLogonRecoveryTask().isSuccess)

        assertEquals(3, xmls.size)
        assertTrue(xmls.none { "PT12H" in it })
        assertTrue(xmls[0], "<ExecutionTimeLimit>PT1050M</ExecutionTimeLimit>" in xmls[0])
        assertTrue(xmls[1], "<ExecutionTimeLimit>PT0S</ExecutionTimeLimit>" in xmls[1])
        assertTrue(xmls[2], "<ExecutionTimeLimit>PT0S</ExecutionTimeLimit>" in xmls[2])

        assertEquals("PT90M", WindowsTaskScheduler.recordingExecutionTimeLimit(0L, 30L * 60_000L))
        assertEquals("PT0S", WindowsTaskScheduler.recordingExecutionTimeLimit(0L, null))
    }

    @Test
    fun reconcileReArmsTasksWithWindowSizedLimitsWhenEndsAreKnown() = withPaths("dialbird-d52-reconcile-") { paths, _ ->
        val xmls = ArrayList<String>()
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { cmd ->
            if (cmd.contains("/Create")) xmls += readUtf16Xml(File(cmd[cmd.indexOf("/XML") + 1]))
            Result.success("")
        })
        val start = System.currentTimeMillis() + 3_600_000L
        val res = scheduler.reconcileRecordingTasks(
            desiredSchedules = mapOf("rec_a" to start),
            activeRecordingIds = emptySet(),
            desiredEnds = mapOf("rec_a" to start + 60L * 60_000L),
        )
        assertEquals(listOf("rec_a"), res.updatedTaskIds)
        assertTrue(xmls.single(), "<ExecutionTimeLimit>PT120M</ExecutionTimeLimit>" in xmls.single())
    }

    // ---- D-47 --------------------------------------------------------------------------------------------------

    @Test
    fun momentaryLockProbeDuringStartIsRetriedInsteadOfSkippingTheRecording() = withPaths("dialbird-d47-") { paths, db ->
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        val probe = WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_probe")!!
        val releaser = Thread {
            Thread.sleep(250L)
            probe.close()
        }.apply { start() }
        // Row does not exist: once the lock is obtained the executor reports "Missing", not "already active".
        val res = WindowsDvrExecutor(paths).executeRecording("rec_probe", showToast = false, scheduler = scheduler, dbOverride = db)
        releaser.join()
        assertEquals("Missing", res.finalStatus)

        // Without retries the old behavior silently treated the probe as a running capture.
        WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_probe2")!!.use {
            val noRetry = WindowsDvrExecutor(paths, lockRetryDelaysMs = emptyList())
                .executeRecording("rec_probe2", showToast = false, scheduler = scheduler, dbOverride = db)
            assertEquals(Recording.ACTIVE, noRetry.finalStatus)
        }
    }

    // ---- D-24 --------------------------------------------------------------------------------------------------

    @Test
    fun endedLocalRecordingSurvivesRecoveryWhileItsVolumeIsUnavailable() = withPaths("dialbird-volume-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        val root = File(paths.rootDir, "custom-volume")
        val now = System.currentTimeMillis()
        val captureDir = File(root, "rec_usb")
        assertTrue(captureDir.mkdirs())
        val part = File(captureDir, "stream.ts").apply { writeBytes(ByteArray(188 * 4) { 0x47 }) }
        val row = rec("rec_usb", Recording.ACTIVE, now - 60_000, now - 1_000)
            .copy(safDocumentUri = captureDir.toURI().toString())
        prefs.edit(commit = true) { putString(Recording.PREF_DVR_SAF_TREE_URI, root.toURI().toString()) }
        val dao = db.recordingDao()
        dao.upsert(row)
        val detached = File(paths.rootDir, "detached-volume")
        Files.move(root.toPath(), detached.toPath())
        DesktopRecordingRecovery.recoverInterruptedActive(row, dao, paths, prefs, { SmbDvrConfig() }, now)
        val recovered = dao.find(row.id)!!
        assertEquals(Recording.PARTIAL, recovered.status)
        assertFalse(root.exists())
        Files.move(detached.toPath(), root.toPath())
        assertEquals(listOf(part), WindowsRecordingStorage.resolveLocalPlayableFiles(recovered, paths, prefs))
    }

    @Test
    fun recoveryResumesOpenWindowsAndOnlyFinalizesEndedOnes() = withPaths("dialbird-d24-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        val dao = db.recordingDao()
        val now = System.currentTimeMillis()
        dao.upsert(rec("rec_open", Recording.ACTIVE, now - 1_200_000L, now + 6_000_000L, channelId = "ch-1"))
        dao.upsert(rec("rec_ended_media", Recording.ACTIVE, now - 7_200_000L, now - 1_000L, channelId = "ch-2"))
        dao.upsert(rec("rec_ended_empty", Recording.ACTIVE, now - 7_200_000L, now - 1_000L, channelId = "ch-3"))
        dao.upsert(rec("rec_running", Recording.ACTIVE, now - 60_000L, now + 6_000_000L, channelId = "ch-4"))
        File(WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_ended_media")!!, paths, prefs).apply { mkdirs() }, "stream.ts")
            .writeBytes(ByteArray(188 * 4) { 0x47 })
        val noSmb = { com.dialbird.app.data.config.SmbDvrConfig() }

        suspend fun recover(id: String) = DesktopRecordingRecovery.recoverInterruptedActive(dao.find(id)!!, dao, paths, prefs, noSmb, now)

        assertEquals(DesktopRecordingRecovery.Outcome.RESUME, recover("rec_open"))
        dao.find("rec_open")!!.let {
            assertEquals(Recording.SCHEDULED, it.status)
            assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, it.detailCode)
        }
        assertEquals(DesktopRecordingRecovery.Outcome.FINALIZED, recover("rec_ended_media"))
        assertEquals(Recording.PARTIAL, dao.find("rec_ended_media")!!.status)
        assertEquals(DesktopRecordingRecovery.Outcome.FINALIZED, recover("rec_ended_empty"))
        assertEquals(Recording.FAILED, dao.find("rec_ended_empty")!!.status)
        assertEquals("", dao.find("rec_ended_empty")!!.detail) // UI localizes INTERRUPTED (D-45)

        WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_running")!!.use {
            assertEquals(DesktopRecordingRecovery.Outcome.STILL_RUNNING, recover("rec_running"))
        }
        assertEquals(Recording.ACTIVE, dao.find("rec_running")!!.status)
    }

    @Test
    fun resumedCaptureAppendsANewSessionPartAndEndsPartial() = withPaths("dialbird-d24-capture-") { paths, db ->
        val running = AtomicBoolean(true)
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val packet = ByteArray(188) { i -> if (i == 0) 0x47 else (i and 0x7F).toByte() }
        val acceptThread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    sock.use { client ->
                        val out = client.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        runCatching {
                            while (running.get()) {
                                repeat(20) { out.write(packet) }
                                out.flush()
                                Thread.sleep(80L)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val prefs = WindowsPreferencesStore(paths)
            db.playlistSourceDao().upsert(source())
            db.channelDao().insertBatch(
                listOf(ChannelEntity("ch-1", "src-1", "http://127.0.0.1:${server.localPort}/live.ts", title = "News", canonicalKey = "news")),
            )
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
            dao.upsert(rec("rec_resume", Recording.ACTIVE, now - 600_000L, now + 60_000L))
            val recDir = WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_resume")!!, paths, prefs).apply { mkdirs() }
            val firstPart = File(recDir, "stream.ts").apply { writeBytes(ByteArray(188 * 10) { 0x47 }) }
            val firstBytes = firstPart.readBytes()

            // Simulate recovery a moment earlier (the window must still have >= 30 s left at that time).
            val outcome = DesktopRecordingRecovery.recoverInterruptedActive(
                dao.find("rec_resume")!!, dao, paths, prefs, { com.dialbird.app.data.config.SmbDvrConfig() }, now - 60_000L,
            )
            assertEquals(DesktopRecordingRecovery.Outcome.RESUME, outcome)

            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val result = captureUntilWritten("rec_resume", paths, db, scheduler, File(recDir, "session-1/stream.ts"))

            val saved = dao.find("rec_resume")!!
            assertEquals(result.detail, Recording.PARTIAL, saved.status)
            assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, saved.detailCode)
            assertTrue("First run's part must never be overwritten", firstBytes.contentEquals(firstPart.readBytes()))
            val sessionPart = File(recDir, "session-1/stream.ts")
            assertTrue("Resumed capture must land in a new session part", sessionPart.isFile && sessionPart.length() >= 188L)
            val parts = WindowsRecordingStorage.resolveLocalPlayableFiles(saved, paths, prefs)
            assertEquals(firstPart.canonicalPath, parts.first().canonicalPath)
            assertEquals(sessionPart.canonicalPath, parts.last().canonicalPath)
        } finally {
            running.set(false)
            runCatching { server.close() }
            acceptThread.join(1_000L)
        }
    }

    @Test
    fun newCaptureDirectoryNeverReusesAnExistingPart() {
        val dir = Files.createTempDirectory("dialbird-session-dir-").toFile()
        try {
            assertEquals(dir, WindowsRecordingStorage.newCaptureDirectory(dir))
            File(dir, "stream.ts").writeBytes(ByteArray(188))
            assertEquals(File(dir, "session-1"), WindowsRecordingStorage.newCaptureDirectory(dir))
            File(dir, "session-1").mkdirs()
            File(dir, "session-3").mkdirs()
            assertEquals(File(dir, "session-4"), WindowsRecordingStorage.newCaptureDirectory(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Loopback MPEG-TS source that streams packets until the block returns. */
    private suspend fun withTsServer(block: suspend (port: Int) -> Unit) {
        val running = AtomicBoolean(true)
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val packet = ByteArray(188) { i -> if (i == 0) 0x47 else (i and 0x7F).toByte() }
        val acceptThread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    sock.use { client ->
                        val out = client.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        runCatching {
                            while (running.get()) {
                                repeat(20) { out.write(packet) }
                                out.flush()
                                Thread.sleep(80L)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        try {
            block(server.localPort)
        } finally {
            running.set(false)
            runCatching { server.close() }
            acceptThread.join(1_000L)
        }
    }

    @Test
    fun resumedNasRecordingPlaysTheNasPartFirstThenTheLocalPart() = withPaths("dialbird-d24-nas-") { paths, db ->
        withTsServer { port ->
            val prefs = WindowsPreferencesStore(paths)
            db.playlistSourceDao().upsert(source())
            db.channelDao().insertBatch(listOf(ChannelEntity("ch-1", "src-1", "http://127.0.0.1:$port/live.ts", title = "News", canonicalKey = "news")))
            val nas = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr")
            val nasRel = "Dialbird\\Evening_News_rec_nas.ts"
            val now = System.currentTimeMillis()
            val dao = db.recordingDao()
            // Run 1 captured only to the NAS (nothing local), then the machine rebooted mid-window.
            dao.upsert(
                rec("rec_nas", Recording.ACTIVE, now - 600_000L, now + 60_000L)
                    .copy(smbRelativePath = nasRel, smbTargetId = SmbRecordingStorage.computeTargetId(nas)),
            )
            assertEquals(
                DesktopRecordingRecovery.Outcome.RESUME,
                DesktopRecordingRecovery.recoverInterruptedActive(dao.find("rec_nas")!!, dao, paths, prefs, { nas }, now - 60_000L),
            )

            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            captureUntilWritten("rec_nas", paths, db, scheduler, File(WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_nas")!!, paths, prefs), "stream.ts"))

            val saved = dao.find("rec_nas")!!
            assertEquals(Recording.PARTIAL, saved.status)
            assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, saved.detailCode)
            assertEquals("", saved.detail)
            assertEquals("The resumed run must not replace run 1's NAS part", nasRel, saved.smbRelativePath)
            val localParts = WindowsRecordingStorage.resolveLocalPlayableFiles(saved, paths, prefs)
            assertTrue("Run 2 continues into a local part", localParts.isNotEmpty())

            var nasBytes = 188L * 1_000L
            val sched = WindowsRecordingScheduler(
                paths = paths,
                prefs = prefs,
                smbSecretStore = InMemorySecretStore().apply { setSmbDvrConfig(nas) },
                dbProvider = { db },
                scheduler = scheduler,
                smbByteSizeProbe = { _, rel -> if (rel == nasRel) nasBytes else null },
            )
            assertEquals(
                listOf(SmbRecordingStorage.buildSmbUriString(nasRel)) + localParts.map { it.toURI().toString() },
                sched.resolvePlaybackUris(saved),
            )
            // An empty NAS part is not put in front of the playable local part.
            nasBytes = 0L
            assertEquals(localParts.map { it.toURI().toString() }, sched.resolvePlaybackUris(saved))
            sched.close()
        }
    }

    @Test
    fun resumedPreflightDistinguishesUnknownPriorMediaFromConfirmedAbsence() = withPaths("dialbird-resume-preflight-") { paths, db ->
        val now = System.currentTimeMillis()
        val dao = db.recordingDao()
        db.playlistSourceDao().upsert(source())
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        val executor = WindowsDvrExecutor(paths)
        val missing = rec("missing", Recording.SCHEDULED, now - 600_000L, now + 600_000L,
            channelId = "gone", detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED)
        val detached = missing.copy(id = "detached", channelId = "gone-local",
            safDocumentUri = File(paths.rootDir, "detached-disk/detached").toURI().toString())
        val mountPoint = File(paths.rootDir, "empty-mount").apply { mkdirs() }
        val unmounted = missing.copy(id = "unmounted", channelId = "gone-usb",
            safDocumentUri = File(mountPoint, "unmounted").toURI().toString())
        val nas = missing.copy(id = "nas", channelId = "gone-nas", smbRelativePath = "prior.ts")
        for ((row, expected) in listOf(
            missing to Recording.FAILED, detached to Recording.PARTIAL, unmounted to Recording.PARTIAL, nas to Recording.PARTIAL,
        )) {
            dao.upsert(row)
            val result = executor.executeRecording(row.id, showToast = false, scheduler = scheduler, dbOverride = db)
            assertEquals(expected, result.finalStatus)
            val stored = dao.find(row.id)!!
            assertEquals(expected, stored.status)
            assertEquals(row.safDocumentUri, stored.safDocumentUri)
            assertEquals(row.smbRelativePath, stored.smbRelativePath)
        }
    }

    @Test
    fun resumedRunThatCannotResolveItsChannelKeepsThePriorPartAsInterruptedResumed() = withPaths("dialbird-d24-nochannel-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        db.playlistSourceDao().upsert(source())
        val now = System.currentTimeMillis()
        val dao = db.recordingDao()
        dao.upsert(
            rec(
                "rec_gone",
                Recording.SCHEDULED,
                now - 600_000L,
                now + 600_000L,
                channelId = "ch-missing",
                detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
            ),
        )
        File(WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_gone")!!, paths, prefs).apply { mkdirs() }, "stream.ts")
            .writeBytes(ByteArray(188 * 4) { 0x47 })
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        val result = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            .executeRecording("rec_gone", showToast = false, scheduler = scheduler, dbOverride = db)
        assertTrue(result.success)
        dao.find("rec_gone")!!.let {
            assertEquals(Recording.PARTIAL, it.status)
            assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, it.detailCode)
            assertEquals("", it.detail)
        }

        // A resumed capture interrupted again (its ACTIVE row keeps INTERRUPTED_RESUMED) still reports it.
        dao.upsert(
            rec(
                "rec_twice",
                Recording.ACTIVE,
                now - 600_000L,
                now - 1_000L,
                channelId = "ch-2",
                detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
            ),
        )
        File(WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_twice")!!, paths, prefs).apply { mkdirs() }, "stream.ts")
            .writeBytes(ByteArray(188 * 4) { 0x47 })
        assertEquals(
            DesktopRecordingRecovery.Outcome.FINALIZED,
            DesktopRecordingRecovery.recoverInterruptedActive(dao.find("rec_twice")!!, dao, paths, prefs, { SmbDvrConfig() }, now),
        )
        assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, dao.find("rec_twice")!!.detailCode)
    }

    // ---- D-45 / D-46 -------------------------------------------------------------------------------------------

    @Test
    fun schedulerConflictsAreTypedSoTheUiCanLocalizeThem() = withPaths("dialbird-d45-") { paths, db ->
        db.playlistSourceDao().upsert(source(maxConnections = 1))
        val sched = WindowsRecordingScheduler(
            paths = paths,
            prefs = WindowsPreferencesStore(paths),
            smbSecretStore = DesktopCredentialStore(paths.secretsFile),
            dbProvider = { db },
            scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") }),
        )
        val start = System.currentTimeMillis() + 3_600_000L
        sched.scheduleRecording(rec("rec_a", Recording.SCHEDULED, start, start + 1_800_000L), 0, 0)

        fun reasonOf(block: suspend () -> Unit): DvrScheduleErrorReason? = try {
            runBlocking { block() }
            null
        } catch (e: IllegalArgumentException) {
            (e as? DvrScheduleFailure)?.reason
        }
        assertEquals(
            DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
            reasonOf { sched.scheduleRecording(rec("rec_b", Recording.SCHEDULED, start + 60_000L, start + 600_000L), 0, 0) },
        )
        assertEquals(
            DvrScheduleErrorReason.CONNECTION_OVERLAP,
            reasonOf { sched.scheduleRecording(rec("rec_c", Recording.SCHEDULED, start, start + 600_000L, channelId = "ch-9"), 0, 0) },
        )
        assertEquals(
            DvrScheduleErrorReason.WINDOW_ENDED,
            reasonOf { sched.scheduleRecording(rec("rec_d", Recording.SCHEDULED, start - 7_200_000L, start - 7_000_000L), 0, 0) },
        )
        assertEquals(
            DvrScheduleErrorReason.SOURCE_DISABLED,
            reasonOf {
                db.playlistSourceDao().upsert(source("src-off").copy(enabled = false))
                sched.scheduleRecording(rec("rec_e", Recording.SCHEDULED, start, start + 1_000L).copy(sourceId = "src-off"), 0, 0)
            },
        )
        sched.close()
    }

    @Test
    fun recordNowFallsBackToDirectAgentLaunchWhenTaskSchedulerRefusesRun() = withPaths("dialbird-d46-") { paths, db ->
        db.playlistSourceDao().upsert(source())
        val launched = ArrayList<String>()
        var fallbackWorks = true
        val taskScheduler = WindowsTaskScheduler(paths, commandRunner = { cmd ->
            if (cmd.contains("/Run")) Result.failure(IllegalStateException("schtasks failed (1): Access is denied.")) else Result.success("OK")
        })
        val sched = WindowsRecordingScheduler(
            paths = paths,
            prefs = WindowsPreferencesStore(paths),
            smbSecretStore = DesktopCredentialStore(paths.secretsFile),
            dbProvider = { db },
            scheduler = taskScheduler,
            outOfProcessRecordingLauncher = { id -> launched += id; fallbackWorks },
            dueStartGraceMs = 200L,
        )
        val now = System.currentTimeMillis()
        sched.scheduleRecording(rec("rec_now", Recording.SCHEDULED, now, now + 1_800_000L), 0, 0)
        assertEquals(listOf("rec_now"), launched)
        assertEquals(Recording.SCHEDULED, db.recordingDao().find("rec_now")!!.status)

        // Nothing can start it: no "Recording started" toast over a dead row, and the row is not left SCHEDULED.
        fallbackWorks = false
        try {
            sched.scheduleRecording(rec("rec_dead", Recording.SCHEDULED, now, now + 1_800_000L, channelId = "ch-2"), 0, 0)
            fail("A capture that nothing can start must surface an error")
        } catch (e: DvrScheduleUnavailableException) {
            assertEquals(DvrScheduleErrorReason.OS_SCHEDULER_FAILED, e.reason)
        }
        assertEquals(Recording.FAILED, db.recordingDao().find("rec_dead")!!.status)
        sched.close()
    }

    @Test
    fun recordNowAcceptsACaptureStartedByTheTasksOwnTriggerAfterRunWasRefused() = withPaths("dialbird-d46-race-") { paths, db ->
        db.playlistSourceDao().upsert(source())
        val commands = java.util.Collections.synchronizedList(ArrayList<List<String>>())
        val taskScheduler = WindowsTaskScheduler(paths, commandRunner = { cmd ->
            commands += cmd
            if (cmd.contains("/Run")) Result.failure(IllegalStateException("schtasks failed (1): Access is denied.")) else Result.success("OK")
        })
        val claimer = ArrayList<Thread>()
        val sched = WindowsRecordingScheduler(
            paths = paths,
            prefs = WindowsPreferencesStore(paths),
            smbSecretStore = DesktopCredentialStore(paths.secretsFile),
            dbProvider = { db },
            scheduler = taskScheduler,
            // Neither /Run nor the direct launch worked, but the task's own trigger starts the agent moments later.
            outOfProcessRecordingLauncher = { id ->
                claimer += Thread {
                    Thread.sleep(300L)
                    runBlocking {
                        db.recordingDao().transitionWithCode(id, Recording.SCHEDULED, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE)
                    }
                }.apply { start() }
                false
            },
            dueStartGraceMs = 5_000L,
        )
        val now = System.currentTimeMillis()
        // No "could not be started" error, and the running capture's task is not deleted under it.
        sched.scheduleRecording(rec("rec_race", Recording.SCHEDULED, now, now + 1_800_000L), 0, 0)
        claimer.forEach { it.join(2_000L) }
        assertEquals(Recording.ACTIVE, db.recordingDao().find("rec_race")!!.status)
        assertFalse(commands.any { it.contains("/Delete") })
        sched.close()
    }

    @Test
    fun executorTransitionsWriteBlankDetailsSoTheUiLocalizesThem() = withPaths("dialbird-d45-detail-") { paths, db ->
        db.playlistSourceDao().upsert(source())
        val now = System.currentTimeMillis()
        val dao = db.recordingDao()
        dao.upsert(rec("rec_nochannel", Recording.SCHEDULED, now - 1_000L, now + 600_000L, channelId = "ch-missing"))
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        val result = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            .executeRecording("rec_nochannel", showToast = false, scheduler = scheduler, dbOverride = db)
        assertFalse(result.success)
        dao.find("rec_nochannel")!!.let {
            assertEquals(Recording.FAILED, it.status)
            assertEquals(RecordingDetailCodes.STREAM_ERROR, it.detailCode)
            assertEquals("", it.detail)
        }
    }

    // ---- D-22 --------------------------------------------------------------------------------------------------

    @Test
    fun daemonEvaluatesAutoDvrRulesHeadlessly() = withPaths("dialbird-d22-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Owner"))
        db.playlistSourceDao().upsert(source())
        db.channelDao().insertBatch(
            listOf(ChannelEntity("ch-1", "src-1", "http://example.invalid/1.ts", title = "News", tvgIdLower = "news.tv")),
        )
        val nowSec = System.currentTimeMillis() / 1000L
        // The last one is more than 62 hours away, too early to book.
        val airings = listOf(20L, 40L, 60L, 80L).map { hours ->
            EpgProgramEntity(
                sourceId = "src-1",
                tvgIdLower = "news.tv",
                startEpochSec = nowSec + hours * 3_600L,
                endEpochSec = nowSec + hours * 3_600L + 1_800L,
                title = "Evening News",
            )
        }
        db.epgProgramDao().insertBatch(airings)
        db.autoDvrRuleDao().upsert(
            AutoDvrRuleEntity(
                id = "rule-1",
                label = "Evening News",
                ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                matchQuery = "Evening News",
                channelId = "ch-1",
            ),
        )
        val scheduled = ArrayList<Recording>()
        val evaluator = DaemonAutoDvrEvaluator(
            paths = paths,
            prefs = prefs,
            db = db,
            scheduleFn = { item: Recording, _: Int, _: Int, _: List<ScheduledWindowTrim> -> scheduled += item },
        )
        val result = evaluator.evaluateOnce()
        assertNotNull(result)
        assertEquals(airings.take(3).map { it.startEpochSec * 1000L }, scheduled.map { it.startMs })
        assertTrue(scheduled.all { it.channelId == "ch-1" && it.title == "Evening News" })

        // DVR module off: the daemon does nothing.
        scheduled.clear()
        prefs.edit { putBoolean("module_dvr_enabled", false) }
        assertNull(evaluator.evaluateOnce())
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun daemonRefreshesAStaleGuideBeforeAutoDvrOnlyWhenTheGuiIsClosedAndNothingRecords() = withPaths("dialbird-d22-epg-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        var guiRunning = false
        val plans = ArrayList<DaemonEpgRefresher.RefreshPlan>()
        val refresher = DaemonEpgRefresher(
            paths = paths,
            prefs = prefs,
            db = db,
            secretProvider = InMemorySecretStore(),
            nowMs = { nowMs },
            isDesktopUiRunning = { guiRunning },
            refreshAction = { plans += it },
        )
        // Synced 13 h ago with the default 12 h interval: due.
        db.playlistSourceDao().upsert(source().copy(lastSyncEpochSec = nowSec - 13 * 3_600L))

        // No Auto-DVR rule: the daemon leaves the guide to the GUI.
        assertEquals(DaemonEpgRefresher.Outcome.DISABLED, refresher.refreshIfDue())
        db.autoDvrRuleDao().upsert(
            AutoDvrRuleEntity(id = "rule-1", label = "News", ruleType = AutoDvrRuleTypes.CHANNEL_SHOW, matchQuery = "News", channelId = "ch-1"),
        )
        guiRunning = true
        assertEquals(DaemonEpgRefresher.Outcome.GUI_RUNNING, refresher.refreshIfDue())
        guiRunning = false
        db.recordingDao().upsert(rec("rec_live", Recording.ACTIVE, nowMs - 60_000L, nowMs + 600_000L))
        assertEquals(DaemonEpgRefresher.Outcome.BUSY, refresher.refreshIfDue())
        db.recordingDao().upsert(rec("rec_live", Recording.COMPLETE, nowMs - 60_000L, nowMs + 600_000L))
        prefs.edit { putBoolean(DaemonEpgRefresher.PREF_BG_SYNC_ENABLED, false) }
        assertEquals(DaemonEpgRefresher.Outcome.DISABLED, refresher.refreshIfDue())
        prefs.edit { putBoolean(DaemonEpgRefresher.PREF_BG_SYNC_ENABLED, true) }
        assertTrue(plans.isEmpty())
        prefs.edit { putInt(DaemonEpgRefresher.PREF_EPG_REFRESH_HOURS, 2) }
        db.playlistSourceDao().upsert(source().copy(id = "newer", lastSyncEpochSec = nowSec - 3600L))
        db.playlistSourceDao().upsert(source().copy(id = "uninitialized", lastSyncEpochSec = 0L))

        db.extraEpgSourceDao().upsert(ExtraEpgSourceEntity(id = "x-1", name = "Extra", epgUrl = "", lastSyncEpochSec = nowSec - 60L))
        assertEquals(DaemonEpgRefresher.Outcome.REFRESHED, refresher.refreshIfDue())
        assertTrue(plans.single().playlistGuides)
        assertEquals(setOf(source().id), plans.single().playlistIds)
        assertTrue(refresher.nextDelayMs() in 3_599_000L..3_600_000L)
        assertTrue("A fresh extra feed is not refetched", plans.single().extraSources.isEmpty())

        // Fresh guide: nothing to do.
        db.playlistSourceDao().upsert(source().copy(lastSyncEpochSec = nowSec - 3_600L))
        assertEquals(DaemonEpgRefresher.Outcome.NOT_DUE, refresher.refreshIfDue())
        assertEquals(1, plans.size)
    }

    @Test
    fun daemonReportsARefreshWhenOnlyASecondaryGuideFeedIsDown() = withPaths("dialbird-partial-guide-") { paths, db ->
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val format = java.time.format.DateTimeFormatter.ofPattern("uuuuMMddHHmmss Z").withZone(java.time.ZoneOffset.UTC)
        fun time(sec: Long) = format.format(java.time.Instant.ofEpochSecond(sec))
        val client = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain ->
                val good = chain.request().url.encodedPath == "/good.xml"
                val body = "<tv><programme channel=\"news\" start=\"${time(nowSec)}\" stop=\"${time(nowSec + 3_600L)}\">" +
                    "<title>Evening News</title></programme></tv>"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (good) 200 else 503).message("fixture")
                    .body((if (good) body else "").toResponseBody("application/xml".toMediaType())).build()
            }
            .build()
        db.playlistSourceDao().upsert(source().copy(lastSyncEpochSec = nowSec - 13 * 3_600L))
        db.channelDao().insertBatch(
            listOf(
                ChannelEntity(
                    channelId = "ch-1", sourceId = "src-1", streamRef = "https://cdn.example.com/news.ts",
                    tvgId = "news", tvgIdLower = "news", title = "News", visibility = "visible",
                ),
            ),
        )
        db.autoDvrRuleDao().upsert(
            AutoDvrRuleEntity(id = "rule-1", label = "News", ruleType = AutoDvrRuleTypes.CHANNEL_SHOW, matchQuery = "News", channelId = "ch-1"),
        )
        val refresher = DaemonEpgRefresher(
            paths = paths,
            prefs = WindowsPreferencesStore(paths),
            db = db,
            secretProvider = InMemorySecretStore().apply {
                setSecrets(
                    "src-1",
                    SourceSecrets(
                        playlistUrl = "https://provider.example.com/list.m3u",
                        discoveredEpgUrls = listOf("https://guide.example.com/down.xml", "https://guide.example.com/good.xml"),
                    ),
                )
            },
            isDesktopUiRunning = { false },
            httpClient = IptvHttpClient(client),
        )
        assertEquals(DaemonEpgRefresher.Outcome.REFRESHED, refresher.refreshIfDue())
        assertEquals(1, db.epgProgramDao().countForSource("src-1"))
        assertEquals(DaemonEpgRefresher.Outcome.NOT_DUE, refresher.refreshIfDue())
    }

    @Test
    fun desktopUiPresenceFollowsTheGuiSingleInstanceLock() {
        val dir = Files.createTempDirectory("dialbird-ui-lock-").toFile()
        try {
            assertFalse(DesktopUiPresence.isRunning(dir))
            val lockFile = File(dir, DesktopUiPresence.LOCK_FILE_NAME).apply { writeText("") }
            assertFalse("A stale lock file left by a closed GUI is not a running GUI", DesktopUiPresence.isRunning(dir))
            java.nio.channels.FileChannel.open(lockFile.toPath(), java.nio.file.StandardOpenOption.WRITE).use { ch ->
                ch.lock().use { assertTrue(DesktopUiPresence.isRunning(dir)) }
            }
            assertFalse(DesktopUiPresence.isRunning(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- D-21 --------------------------------------------------------------------------------------------------

    @Test
    fun daemonLauncherSpawnsOnlyWhenNoLiveDaemonOwnsThePidFile() = withPaths("dialbird-d21-") { paths, _ ->
        val started = ArrayList<List<String>>()
        val resolver = { "C:\\Dialbird\\dialbird-dvr-agent.exe" to listOf("--data-dir", paths.rootDir.absolutePath) }

        assertFalse(DesktopDvrAgentLauncher.isDaemonAlive(paths))
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.STARTED,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = resolver) { started += it; true },
        )
        assertEquals("--daemon", started.single().last())

        // A live daemon (here: this test JVM) recorded its PID after taking the instance lock: no second spawn.
        DesktopDvrAgentLauncher.writeDaemonPid(paths)
        assertTrue(DesktopDvrAgentLauncher.isDaemonAlive(paths))
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.ALREADY_RUNNING,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = resolver) { started += it; true },
        )
        assertEquals(1, started.size)
        DesktopDvrAgentLauncher.clearDaemonPid(paths)
        assertFalse(DesktopDvrAgentLauncher.daemonPidFile(paths).exists())

        // A stale PID from a crashed daemon does not block the restart.
        DesktopDvrAgentLauncher.daemonPidFile(paths).apply { parentFile.mkdirs() }.writeText("999999999")
        assertFalse(DesktopDvrAgentLauncher.isDaemonAlive(paths))
        // No native agent available (dev run): nothing is spawned.
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.UNAVAILABLE,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = { null }) { started += it; true },
        )
        assertEquals(1, started.size)
    }
}
