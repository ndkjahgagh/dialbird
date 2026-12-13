package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AutoDvrRuleTypes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Optional
import java.util.concurrent.TimeUnit

/** Follow-up review of D-21/D-22: cross-process EPG refresh lease, daemon PID ownership and daemon start paths. */
class V343DaemonLeaseAndPidTest {

    private fun <T> withRoot(prefix: String, block: (File) -> T): T {
        val dir = Files.createTempDirectory(prefix).toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- EPG refresh lease ----------------------------------------------------------------------------------------

    @Test
    fun leaseIsExclusiveAndReleasable() = withRoot("dialbird-lease-") { root ->
        assertEquals(File(File(root, "locks"), "epg-refresh.lock"), EpgRefreshLease.lockFile(root))
        val first = EpgRefreshLease.tryAcquire(root)
        assertNotNull(first)
        assertNull("second holder in the same JVM must not get the lease", EpgRefreshLease.tryAcquire(root))
        assertTrue(EpgRefreshLease.isHeld(root))
        first!!.close()
        first.close() // idempotent
        assertFalse(EpgRefreshLease.isHeld(root))
        EpgRefreshLease.tryAcquire(root)!!.close()
    }

    @Test
    fun leaseHeldByAnotherProcessIsRespectedAndReleasedWhenThatProcessExits() = withRoot("dialbird-lease-xp-") { root ->
        val java = File(File(System.getProperty("java.home"), "bin"), if (File.separatorChar == '\\') "java.exe" else "java")
        val child = ProcessBuilder(
            java.absolutePath,
            "-cp",
            System.getProperty("java.class.path"),
            EpgLeaseHolderMain::class.java.name,
            root.absolutePath,
        ).redirectErrorStream(true).start()
        try {
            val ready = child.inputStream.bufferedReader().readLine()
            assertEquals("HELD", ready)
            assertNull("lease held by another process", EpgRefreshLease.tryAcquire(root))
            val waited = runBlocking { EpgRefreshLease.acquire(root, timeoutMs = 300L, pollMs = 50L) }
            assertNull(waited)
        } finally {
            runCatching { child.outputStream.close() } // child releases and exits on stdin EOF
            if (!child.waitFor(20, TimeUnit.SECONDS)) child.destroyForcibly()
        }
        val after = runBlocking { EpgRefreshLease.acquire(root, timeoutMs = 10_000L, pollMs = 50L) }
        assertNotNull("the OS releases the lease with its process", after)
        after!!.close()
    }

    // ---- Daemon guide refresh under the lease ---------------------------------------------------------------------

    private fun withPaths(block: suspend (WindowsPlatformPaths, DialbirdDatabase) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-lease-epg-").toFile()
        val paths = WindowsPlatformPaths.detect(dir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            block(paths, db)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun daemonRefreshSkipsWhileTheLeaseIsHeldAndHoldsItForTheWholeRefresh() = withPaths { paths, db ->
        val prefs = WindowsPreferencesStore(paths)
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        var guiRunning = false
        var heldDuringRefresh: Boolean? = null
        var refreshes = 0
        val refresher = DaemonEpgRefresher(
            paths = paths,
            prefs = prefs,
            db = db,
            secretProvider = InMemorySecretStore(),
            nowMs = { nowMs },
            isDesktopUiRunning = { guiRunning },
            refreshAction = {
                refreshes++
                heldDuringRefresh = EpgRefreshLease.tryAcquire(paths.rootDir)?.let { it.close(); false } ?: true
            },
        )
        db.playlistSourceDao().upsert(
            PlaylistSourceEntity(
                id = "src-1",
                name = "Test",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                enabled = true,
                lastSyncEpochSec = nowSec - 13 * 3_600L,
            ),
        )
        db.autoDvrRuleDao().upsert(
            AutoDvrRuleEntity(id = "rule-1", label = "News", ruleType = AutoDvrRuleTypes.CHANNEL_SHOW, matchQuery = "News", channelId = "ch-1"),
        )

        // GUI (lease owner) started between the presence check and the refresh: the daemon skips.
        val guiLease = EpgRefreshLease.tryAcquire(paths.rootDir)!!
        assertEquals(DaemonEpgRefresher.Outcome.GUI_RUNNING, refresher.refreshIfDue())
        assertEquals(0, refreshes)
        guiLease.close()

        assertEquals(DaemonEpgRefresher.Outcome.REFRESHED, refresher.refreshIfDue())
        assertEquals(1, refreshes)
        assertEquals("the lease is held while the refresh runs", true, heldDuringRefresh)
        assertFalse("and released afterwards", EpgRefreshLease.isHeld(paths.rootDir))

        // A GUI appearing after the daemon took the lease is waiting for it: the daemon yields.
        val yielding = DaemonEpgRefresher(
            paths = paths,
            prefs = prefs,
            db = db,
            secretProvider = InMemorySecretStore(),
            nowMs = { nowMs },
            isDesktopUiRunning = { guiRunning },
            leaseProvider = {
                guiRunning = true
                EpgRefreshLease.tryAcquire(paths.rootDir)
            },
            refreshAction = { refreshes++ },
        )
        assertEquals(DaemonEpgRefresher.Outcome.GUI_RUNNING, yielding.refreshIfDue())
        assertEquals(1, refreshes)
        assertFalse(EpgRefreshLease.isHeld(paths.rootDir))
    }

    // ---- Daemon PID ownership ------------------------------------------------------------------------------------

    private class FakeInfo(
        private val command: String?,
        private val arguments: Array<String>? = null,
        private val start: Instant? = null,
    ) : ProcessHandle.Info {
        override fun command(): Optional<String> = Optional.ofNullable(command)
        override fun commandLine(): Optional<String> = Optional.empty()
        override fun arguments(): Optional<Array<String>> = Optional.ofNullable(arguments)
        override fun startInstant(): Optional<Instant> = Optional.ofNullable(start)
        override fun totalCpuDuration(): Optional<java.time.Duration> = Optional.empty()
        override fun user(): Optional<String> = Optional.empty()
    }

    @Test
    fun linuxDesktopFallbackNeedsBothDaemonModeAndTheRecordedStart() {
        val started = Instant.ofEpochMilli(1_700_000_000_000L)
        for (launcher in LinuxSystemdScheduler.DESKTOP_LAUNCHER_NAMES) {
            val executable = "/opt/dialbird/bin/$launcher"
            val token = started.toEpochMilli()
            val args = arrayOf("--dvr-agent", "--data-dir", "/var/test/dialbird", "--daemon")
            val daemon = FakeInfo(executable, args, started)
            assertTrue(DesktopDvrAgentLauncher.isDaemonProcess(daemon, token))
            assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(daemon, token + 60_000L))
            assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(daemon, null))
            assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(executable, start = started), token))
            for (other in listOf(
                arrayOf("--daemon"),
                arrayOf("--dvr-agent", "--probe"),
                arrayOf("--dvr-agent", "--record", "test-1"),
                arrayOf("--dvr-agent", "--daemon", "--probe"),
            )) {
                assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(executable, other, started), token))
            }
        }
    }

    @Test
    fun pidReuseByAnUnrelatedOrGuiProcessIsNotTreatedAsTheDaemon() {
        val started = Instant.ofEpochMilli(1_700_000_000_000L)
        val token = started.toEpochMilli()
        val agentExe = "C:\\Program Files\\WindowsApps\\Dialbird_1.0_x64__abc\\app\\dialbird-dvr-agent.exe"

        assertTrue(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(agentExe, start = started), token))
        assertTrue(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo("/opt/dialbird/bin/dialbird-dvr-agent", start = started), null))
        // Same image but a different start time: the PID was reused by a later agent worker or another program.
        assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(agentExe, start = started.plusSeconds(3_600)), token))
        // The GUI of the same package is not the daemon, even though its path contains "dialbird".
        assertFalse(
            DesktopDvrAgentLauncher.isDaemonProcess(
                FakeInfo("C:\\Program Files\\WindowsApps\\Dialbird_1.0_x64__abc\\app\\Dialbird.exe", start = started),
                token,
            ),
        )
        assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo("C:\\Windows\\notepad.exe", start = started), token))
        // An arbitrary JVM is not the daemon by name alone.
        assertFalse(
            DesktopDvrAgentLauncher.isDaemonProcess(
                FakeInfo("C:\\jdk\\bin\\java.exe", arrayOf("-jar", "some-other-app.jar"), started),
                token,
            ),
        )
        assertFalse("args hidden and no ownership token", DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo("C:\\jdk\\bin\\java.exe"), null))
        // Dev daemon: a JVM running the agent main class, or args hidden (Windows) with a matching token.
        assertTrue(
            DesktopDvrAgentLauncher.isDaemonProcess(
                FakeInfo("/usr/lib/jvm/bin/java", arrayOf("-cp", "x", "com.dialbird.app.windows.agent.DvrAgentMainKt", "--daemon"), started),
                token,
            ),
        )
        assertTrue(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo("C:\\jdk\\bin\\javaw.exe", start = started), token))
        // Command hidden (other user): only a matching ownership token vouches for it.
        assertTrue(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(null, start = started), token))
        assertFalse(DesktopDvrAgentLauncher.isDaemonProcess(FakeInfo(null, start = started), null))
    }

    @Test
    fun pidFileCarriesTheStartTimeTokenAndLegacyFilesStillParse() = withRoot("dialbird-pid-") { root ->
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        DesktopDvrAgentLauncher.writeDaemonPid(paths)
        val record = DesktopDvrAgentLauncher.readDaemonPid(paths)!!
        assertEquals(ProcessHandle.current().pid(), record.pid)
        val selfStart = ProcessHandle.current().info().startInstant().map { it.toEpochMilli() }.orElse(null)
        assertEquals(selfStart, record.startEpochMs)
        assertTrue(DesktopDvrAgentLauncher.isDaemonAlive(paths))

        DesktopDvrAgentLauncher.daemonPidFile(paths).writeText("4242\n")
        assertEquals(DesktopDvrAgentLauncher.DaemonPidRecord(4242L, null), DesktopDvrAgentLauncher.readDaemonPid(paths))
        DesktopDvrAgentLauncher.daemonPidFile(paths).writeText("garbage")
        assertNull(DesktopDvrAgentLauncher.readDaemonPid(paths))
        assertFalse(DesktopDvrAgentLauncher.isDaemonAlive(paths))
    }

    @Test
    fun ownPidInTheFileCountsOnlyWithThisProcessesStartTime() = withRoot("dialbird-selfpid-") { root ->
        // The GUI is the only caller: its own PID in the file means the OS reused a crashed daemon's PID for the GUI.
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val self = ProcessHandle.current()
        val selfStart = self.info().startInstant().map { it.toEpochMilli() }.orElse(null)
        assertNotNull(selfStart)
        DesktopDvrAgentLauncher.daemonPidFile(paths).apply { parentFile.mkdirs() }
            .writeText("${self.pid()}\n${selfStart!! - 3_600_000L}\n")
        assertFalse("stale PID file reusing the GUI's PID", DesktopDvrAgentLauncher.isDaemonAlive(paths))
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.STARTED,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = { "agent" to emptyList() }) { true },
        )
        DesktopDvrAgentLauncher.daemonPidFile(paths).writeText("${self.pid()}\n")
        assertFalse("legacy file without a token cannot vouch for the GUI's own PID", DesktopDvrAgentLauncher.isDaemonAlive(paths))
        DesktopDvrAgentLauncher.daemonPidFile(paths).writeText("${self.pid()}\n$selfStart\n")
        assertTrue(DesktopDvrAgentLauncher.isDaemonAlive(paths))
    }

    @Test
    fun agentLaunchLogIsRolledOnceItGrowsPastTheCap() = withRoot("dialbird-launchlog-") { root ->
        val log = File(root, "agent-daemon-launch.log")
        DesktopDvrAgentLauncher.rollLaunchLogIfLarge(log, limitBytes = 1_024L)
        assertFalse(log.exists())
        log.writeText("x".repeat(512))
        DesktopDvrAgentLauncher.rollLaunchLogIfLarge(log, limitBytes = 1_024L)
        assertTrue("under the cap: kept", log.isFile)
        log.writeText("y".repeat(4_096))
        File(root, "agent-daemon-launch.log.1").writeText("older")
        DesktopDvrAgentLauncher.rollLaunchLogIfLarge(log, limitBytes = 1_024L)
        assertFalse(log.exists())
        assertEquals(4_096L, File(root, "agent-daemon-launch.log.1").length())
    }

    // ---- Daemon start paths (MSIX / unpackaged / dev) -------------------------------------------------------------

    @Test
    fun daemonStartReportsDisabledUnavailableStartedAndFailed() = withRoot("dialbird-start-") { root ->
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val started = ArrayList<List<String>>()
        val resolver = { "C:\\Dialbird\\dialbird-dvr-agent.exe" to listOf("--data-dir", root.absolutePath) }

        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.DISABLED,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = false, commandResolver = resolver) { started += it; true },
        )
        assertEquals(
            "dev run without a native launcher spawns nothing",
            DesktopDvrAgentLauncher.DaemonStartResult.UNAVAILABLE,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = { null }) { started += it; true },
        )
        assertTrue(started.isEmpty())
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.FAILED,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = resolver) { false },
        )
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.STARTED,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = resolver) { started += it; true },
        )
        assertEquals(listOf("C:\\Dialbird\\dialbird-dvr-agent.exe", "--data-dir", root.absolutePath, "--daemon"), started.single())
        DesktopDvrAgentLauncher.writeDaemonPid(paths)
        assertEquals(
            DesktopDvrAgentLauncher.DaemonStartResult.ALREADY_RUNNING,
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver = resolver) { started += it; true },
        )
        assertEquals(1, started.size)
    }
}

/** Child process for the cross-process lease test: holds the lease until its stdin closes. */
object EpgLeaseHolderMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val lease = EpgRefreshLease.tryAcquire(File(args[0]))
        println(if (lease != null) "HELD" else "BUSY")
        System.out.flush()
        while (System.`in`.read() >= 0) {
            // Wait for EOF.
        }
        lease?.close()
    }
}
