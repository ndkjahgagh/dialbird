package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList

/** Desktop DVR paths that used to lose a recording which could still have been captured. */
class DvrMissedRecordingRegressionTest {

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

    private fun rec(id: String, startMs: Long, endMs: Long) = Recording(
        id = id,
        channelId = "ch-1",
        sourceId = "src-1",
        channelTitle = "News",
        groupKey = "News",
        feedKey = "news",
        title = "Evening News",
        startMs = startMs,
        endMs = endMs,
        status = Recording.SCHEDULED,
    )

    private fun source(lastSyncEpochSec: Long = 0L) = PlaylistSourceEntity(
        id = "src-1",
        name = "Test",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        maxConnections = 2,
        enabled = true,
        lastSyncEpochSec = lastSyncEpochSec,
    )

    private suspend fun seedChannel(db: DialbirdDatabase, port: Int) {
        db.playlistSourceDao().upsert(source())
        db.channelDao().insertBatch(
            listOf(ChannelEntity("ch-1", "src-1", "http://127.0.0.1:$port/live.ts", title = "News", canonicalKey = "news")),
        )
    }

    /** In-memory Task Scheduler holding the XML of every registered task. */
    private class FakeSchtasks {
        val tasks = LinkedHashMap<String, String>()
        val deleted = ArrayList<String>()

        fun run(cmd: List<String>): Result<String> {
            fun arg(name: String) = cmd[cmd.indexOf(name) + 1]
            return when {
                "/Create" in cmd -> {
                    val bytes = File(arg("/XML")).readBytes()
                    tasks[arg("/TN")] = String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                    Result.success("SUCCESS")
                }
                "/Delete" in cmd -> {
                    deleted += arg("/TN")
                    tasks.remove(arg("/TN"))
                    Result.success("SUCCESS")
                }
                "/XML" in cmd -> Result.success(tasks.getValue(arg("/TN")))
                "CSV" in cmd -> Result.success(tasks.keys.joinToString("\n") { "\"$it\",\"N/A\",\"Ready\"" })
                else -> Result.success("SUCCESS")
            }
        }
    }

    @Test
    fun packagedInstallKeepsAndRestoresWakeTasksDaysAhead() {
        val tempDir = Files.createTempDirectory("dialbird-packaged-horizon-").toFile()
        try {
            // Simulate package identity without querying a real package or profile.
            val constructor = DesktopPlatformPaths::class.java.getDeclaredConstructor(
                DesktopOs::class.java, Boolean::class.javaPrimitiveType, String::class.java,
                String::class.java, File::class.java, File::class.java,
            )
            val paths = WindowsPlatformPaths.fromDesktopPaths(
                constructor.newInstance(
                    DesktopOs.WINDOWS, true, "test-package", "test-family",
                    tempDir.resolve("LocalState/Dialbird"), tempDir.resolve("Videos/Dialbird"),
                ),
            )
            assertTrue(paths.isPackaged)
            val schtasks = FakeSchtasks()
            val scheduler = WindowsTaskScheduler(paths, commandRunner = { cmd -> schtasks.run(cmd) })
            val start = System.currentTimeMillis() + 72L * 3_600_000L
            val desired = mapOf("rec_far" to start)
            val taskName = scheduler.recordingTaskName("rec_far")

            assertTrue(scheduler.scheduleRecordingWindowTask("rec_far", start, start + 3_600_000L).isSuccess)
            val kept = scheduler.reconcileRecordingTasks(desired)
            assertTrue(kept.removedTaskIds.isEmpty())
            assertTrue(schtasks.deleted.isEmpty())
            assertTrue(taskName in schtasks.tasks)

            schtasks.tasks.clear()
            assertEquals(listOf("rec_far"), scheduler.reconcileRecordingTasks(desired).updatedTaskIds)
            assertTrue(taskName in schtasks.tasks)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun verifyMovedAgentIsReRegistered(
        root: File,
        schedulerFor: (agent: File) -> DesktopDvrScheduler,
        definition: () -> String,
    ) {
        val oldAgent = File(root, "old-agent").apply { writeText("stub") }
        val newAgent = File(root, "new-agent").apply { writeText("stub") }
        val desired = mapOf("rec_1" to System.currentTimeMillis() + 6L * 3_600_000L)

        val original = schedulerFor(oldAgent)
        assertEquals(listOf("rec_1"), original.reconcileRecordingTasks(desired).updatedTaskIds)
        assertTrue(definition().contains("old-agent"))
        assertTrue(original.reconcileRecordingTasks(desired).updatedTaskIds.isEmpty())

        val moved = schedulerFor(newAgent)
        assertEquals(listOf("rec_1"), moved.reconcileRecordingTasks(desired).updatedTaskIds)
        assertTrue(definition().contains("new-agent"))
        assertFalse(definition().contains("old-agent"))
        assertTrue(moved.reconcileRecordingTasks(desired).updatedTaskIds.isEmpty())
    }

    @Test
    fun windowsReconcileReRegistersTasksOfAMovedAgent() = withPaths("dialbird-moved-win-") { paths, _ ->
        val schtasks = FakeSchtasks()
        verifyMovedAgentIsReRegistered(
            root = paths.rootDir,
            schedulerFor = { WindowsTaskScheduler(paths, agentExeOverride = it, commandRunner = { cmd -> schtasks.run(cmd) }) },
            definition = { schtasks.tasks.values.single() },
        )
    }

    // Both tests model successful bootstraps. List the loaded jobs just as launchctl would.
    private fun loadedLaunchAgents(dir: File, cmd: List<String>): Result<String> =
        if (cmd == listOf("launchctl", "list")) {
            Result.success(dir.listFiles().orEmpty().filter { it.extension == "plist" }
                .joinToString("\n") { "-\t0\t${it.nameWithoutExtension}" })
        } else Result.success("OK")

    @Test
    fun macReconcileReRegistersPlistsOfAMovedAgent() = withPaths("dialbird-moved-mac-") { paths, _ ->
        val agentsDir = File(paths.rootDir, "LaunchAgents").apply { mkdirs() }
        verifyMovedAgentIsReRegistered(
            root = paths.rootDir,
            schedulerFor = {
                MacOsLaunchdScheduler(
                    paths,
                    launchAgentsDirOverride = agentsDir,
                    agentExeOverride = it,
                    commandRunner = { cmd -> loadedLaunchAgents(agentsDir, cmd) },
                    domainTargetProvider = { "gui/501" },
                )
            },
            definition = { agentsDir.listFiles { f -> f.name.endsWith(".plist") }!!.single().readText() },
        )
    }

    @Test
    fun macReconcileMovesTriggersToANewSystemTimeZone() = withPaths("dialbird-zone-mac-") { paths, _ ->
        val agentsDir = File(paths.rootDir, "LaunchAgents").apply { mkdirs() }
        val newYork = ZoneId.of("America/New_York")
        val losAngeles = ZoneId.of("America/Los_Angeles")
        var systemZone = newYork
        val scheduler = MacOsLaunchdScheduler(
            paths,
            launchAgentsDirOverride = agentsDir,
            agentExeOverride = File(paths.rootDir, "agent").apply { writeText("stub") },
            commandRunner = { cmd -> loadedLaunchAgents(agentsDir, cmd) },
            domainTargetProvider = { "gui/501" },
            zoneIdProvider = { systemZone },
        )
        val start = Instant.now().plus(48, ChronoUnit.HOURS)
        val desired = mapOf("rec_1" to start.toEpochMilli())
        fun triggerHour(): Int {
            val plist = agentsDir.listFiles { f -> f.name.endsWith(".plist") }!!.single().readText()
            return Regex("<key>Hour</key>\\s*<integer>(\\d+)</integer>").find(plist)!!.groupValues[1].toInt()
        }

        assertEquals(listOf("rec_1"), scheduler.reconcileRecordingTasks(desired).updatedTaskIds)
        assertEquals(start.atZone(newYork).hour, triggerHour())
        assertTrue(scheduler.reconcileRecordingTasks(desired).updatedTaskIds.isEmpty())

        systemZone = losAngeles
        assertEquals(listOf("rec_1"), scheduler.reconcileRecordingTasks(desired).updatedTaskIds)
        assertEquals(start.atZone(losAngeles).hour, triggerHour())
        assertTrue(scheduler.reconcileRecordingTasks(desired).updatedTaskIds.isEmpty())
    }

    @Test
    fun followedProgrammesWithAutoRecordKeepTheDaemonGuideFresh() = withPaths("dialbird-follow-epg-") { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        val nowMs = System.currentTimeMillis()
        db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Owner"))
        db.playlistSourceDao().upsert(source(lastSyncEpochSec = nowMs / 1000L - 13 * 3_600L))
        val plans = ArrayList<DaemonEpgRefresher.RefreshPlan>()
        val refresher = DaemonEpgRefresher(
            paths = paths,
            prefs = prefs,
            db = db,
            secretProvider = InMemorySecretStore(),
            nowMs = { nowMs },
            isDesktopUiRunning = { false },
            refreshAction = { plans += it },
        )
        val follow = FollowedProgrammeRule(id = "f-1", titleQuery = "Evening News", autoRecord = true, createdAtEpochMs = 1L)

        for (inactive in listOf(follow.copy(autoRecord = false), follow.copy(deleted = true), follow.copy(titleQuery = " "))) {
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(inactive))
            assertEquals(DaemonEpgRefresher.Outcome.DISABLED, refresher.refreshIfDue())
        }
        assertTrue(plans.isEmpty())

        UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(follow))
        assertEquals(DaemonEpgRefresher.Outcome.REFRESHED, refresher.refreshIfDue())
        assertTrue(plans.single().playlistGuides)
    }

    private fun classifyWithoutMedia(
        captureError: Throwable? = null,
        stoppedByUser: Boolean = false,
        wasCancelled: Boolean = false,
        resumed: Boolean = false,
        daemonShutdownMidWindow: Boolean = true,
    ): Pair<String, String> {
        val (status, code, _) = WindowsDvrExecutor.classifyCaptureOutcome(
            hasMedia = false,
            captureError = captureError,
            stoppedByUser = stoppedByUser,
            wasCancelled = wasCancelled,
            captureNote = "",
            storageFallback = null,
            resumed = resumed,
            daemonShutdownMidWindow = daemonShutdownMidWindow,
        )
        return status to code
    }

    @Test
    fun shutdownBeforeAnyMediaRequeuesUnlessTheUserStoppedOrTheCaptureHadFailed() {
        assertEquals(Recording.SCHEDULED to RecordingDetailCodes.SCHEDULED, classifyWithoutMedia())
        assertEquals(Recording.SCHEDULED to RecordingDetailCodes.SCHEDULED, classifyWithoutMedia(wasCancelled = true))
        assertEquals(Recording.SCHEDULED to RecordingDetailCodes.INTERRUPTED_RESUMED, classifyWithoutMedia(resumed = true))
        assertEquals(Recording.FAILED to RecordingDetailCodes.STOPPED_BY_USER, classifyWithoutMedia(stoppedByUser = true))
        assertEquals(
            Recording.FAILED to RecordingDetailCodes.PROTECTED_STREAM,
            classifyWithoutMedia(captureError = CaptureError("protected", RecordingDetailCodes.PROTECTED_STREAM)),
        )
        assertEquals(
            "a cancellation after the window is not a user stop",
            Recording.FAILED to RecordingDetailCodes.INTERRUPTED,
            classifyWithoutMedia(wasCancelled = true, daemonShutdownMidWindow = false),
        )
    }

    @Test
    fun daemonShutdownWhileTheProviderIsSilentLeavesTheRecordingDue() = withPaths("dialbird-silent-shutdown-") { paths, db ->
        val connections = CopyOnWriteArrayList<Socket>()
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        // Accepts connections but never answers, like a provider that is down.
        val acceptThread = Thread {
            while (!server.isClosed) connections += runCatching { server.accept() }.getOrNull() ?: break
        }.apply { isDaemon = true; start() }
        try {
            seedChannel(db, server.localPort)
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(rec("rec_silent", now - 1_000L, now + 600_000L))
            val schtasks = FakeSchtasks()
            val scheduler = WindowsTaskScheduler(paths, commandRunner = { cmd -> schtasks.run(cmd) })
            val executor = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
            val result = coroutineScope {
                val run = async(Dispatchers.IO) {
                    executor.executeRecording("rec_silent", showToast = false, scheduler = scheduler, dbOverride = db)
                }
                withTimeout(30_000L) {
                    while (connections.isEmpty() && !run.isCompleted) delay(20L)
                    while (!run.isCompleted) {
                        executor.stopAllActiveCaptures()
                        delay(50L)
                    }
                }
                run.await()
            }

            assertEquals(result.detail, Recording.SCHEDULED, result.finalStatus)
            val row = db.recordingDao().find("rec_silent")!!
            assertEquals(Recording.SCHEDULED, row.status)
            assertEquals(RecordingDetailCodes.SCHEDULED, row.detailCode)
            assertTrue("the OS task must survive the shutdown", schtasks.deleted.isEmpty())
            assertEquals(listOf("rec_silent"), executor.findDueScheduledIds(dbOverride = db))
        } finally {
            runCatching { server.close() }
            connections.forEach { runCatching { it.close() } }
            acceptThread.join(1_000L)
        }
    }

    private fun WindowsPreferencesStore.setRecordingFolder(dir: File) =
        edit { putString(Recording.PREF_DVR_SAF_TREE_URI, dir.toURI().toString()) }

    @Test
    fun captureFolderIsRecreatedOrFallsBackAndThePickerAlwaysGetsAFolder() = withPaths("dialbird-folder-") { paths, _ ->
        val prefs = WindowsPreferencesStore(paths)
        val item = rec("rec_1", 1L, 2L)
        var fallbacks = 0
        fun resolve() = WindowsRecordingStorage.resolveRecordingDir(item, paths, prefs) { fallbacks++ }

        assertEquals(paths.recordingsDir.resolve("rec_1"), resolve())
        assertEquals(paths.recordingsDir, WindowsRecordingStorage.resolvePickerInitialDir(paths, prefs))

        val deleted = File(paths.rootDir, "Deleted")
        prefs.setRecordingFolder(deleted)
        assertEquals(paths.rootDir.canonicalFile, WindowsRecordingStorage.resolvePickerInitialDir(paths, prefs).canonicalFile)
        assertFalse("opening the picker must not create the folder", deleted.exists())
        assertEquals(deleted.resolve("rec_1").canonicalFile, resolve().canonicalFile)
        assertTrue(deleted.isDirectory)
        assertEquals(deleted.canonicalFile, WindowsRecordingStorage.resolvePickerInitialDir(paths, prefs).canonicalFile)
        assertEquals(0, fallbacks)

        val missingMount = File(paths.rootDir, "usb")
        prefs.setRecordingFolder(File(missingMount, "Dialbird"))
        assertEquals(paths.recordingsDir.resolve("rec_1"), resolve())
        assertEquals(1, fallbacks)
        assertFalse("a missing mount point must never be created", missingMount.exists())
        assertEquals(paths.rootDir.canonicalFile, WindowsRecordingStorage.resolvePickerInitialDir(paths, prefs).canonicalFile)
    }

    @Test
    fun recordingWithAnOfflineFolderIsSavedToTheDefaultFolder() = withPaths("dialbird-offline-folder-") { paths, db ->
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
        try {
            val prefs = WindowsPreferencesStore(paths)
            prefs.setRecordingFolder(File(paths.rootDir, "usb/Dialbird"))
            seedChannel(db, server.address.port)
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(rec("rec_offline", now - 500L, now + 4_500L))
            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val result = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
                .executeRecording("rec_offline", showToast = false, scheduler = scheduler, dbOverride = db)

            val saved = db.recordingDao().find("rec_offline")!!
            assertEquals(result.detail, Recording.COMPLETE, saved.status)
            assertEquals(RecordingDetailCodes.STORAGE_FALLBACK, saved.detailCode)
            val media = WindowsRecordingStorage.resolveLocalPlayableFiles(saved, paths, prefs)
            assertTrue(media.isNotEmpty())
            assertTrue(media.all { it.canonicalFile.startsWith(paths.recordingsDir.canonicalFile) })
        } finally {
            server.stop(0)
        }
    }
}
