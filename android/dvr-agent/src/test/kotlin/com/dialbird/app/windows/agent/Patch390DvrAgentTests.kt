package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingOverlapConflict
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.computeClampedTrimWindow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Patch390DvrAgentTests {

    @Test
    fun dvrAgentSqliteConfigAppliesReducedCacheAndZeroMmapWhileGuiDefaultUnchanged() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-390-sqlite-").toFile()
        try {
            val agentDbFile = File(tempDir, "agent.db")
            val agentDb = DialbirdDatabase.buildJvmDatabase(
                dbFile = agentDbFile,
                cacheSizeKb = DialbirdDatabase.DVR_AGENT_CACHE_SIZE_KB,
                mmapSizeBytes = DialbirdDatabase.DVR_AGENT_MMAP_SIZE_BYTES,
            )
            try {
                assertEquals(-8_000L, DialbirdDatabase.queryJvmPragmaLong(agentDb, "cache_size"))
                assertEquals(0L, DialbirdDatabase.queryJvmPragmaLong(agentDb, "mmap_size"))
            } finally {
                agentDb.close()
            }

            val guiDbFile = File(tempDir, "gui.db")
            val guiDb = DialbirdDatabase.buildJvmDatabase(guiDbFile)
            try {
                assertEquals(-64_000L, DialbirdDatabase.queryJvmPragmaLong(guiDb, "cache_size"))
            } finally {
                guiDb.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionScheduleHandlerCachesLeadingNasProbesAndInvalidatesOnExpiryOrMutation() {
        val tempDir = Files.createTempDirectory("dialbird-390-smb-cache-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(tempDir))
            val clockMs = AtomicLong(1_000_000L)
            val probeCalls = AtomicInteger(0)

            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            val targetId = SmbRecordingStorage.computeTargetId(smbConfig)
            val recId = "rec_cached_nas_1"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            File(recDir, "part1.ts").writeBytes(ByteArray((Recording.MIN_VALID_TS_BYTES + 1024L).toInt()))

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News HD",
                groupKey = "news",
                feedKey = "feed-1",
                title = "Evening News",
                startMs = 500_000L,
                endMs = 900_000L,
                status = Recording.COMPLETE,
                smbRelativePath = "dialbird/part0.ts",
                smbTargetId = targetId,
            )

            val handler = CompanionScheduleHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths),
                json = Json { ignoreUnknownKeys = true },
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
                scheduleLock = Any(),
                getDatabase = { error("DB not needed for DTO test") },
                loadPolicy = { error("Policy not needed for DTO test") },
                canAccessRecording = { _, _, _, _ -> true },
                smbByteSizeProbe = { _, _ ->
                    probeCalls.incrementAndGet()
                    Recording.MIN_VALID_TS_BYTES + 4096L
                },
                nasLeadCacheTtlMs = 60_000L,
            )

            val roots = WindowsRecordingStorage.computeStorageRootPaths(paths, prefs)
            val dto1 = handler.toCompanionDto(rec, precomputedRoots = roots, precomputedSmbConfig = smbConfig)
            val dto2 = handler.toCompanionDto(rec, precomputedRoots = roots, precomputedSmbConfig = smbConfig)
            assertEquals(2, dto1.partCount)
            assertEquals(2, dto2.partCount)
            assertEquals("Second GET within TTL must hit cache without re-probing SMB", 1, probeCalls.get())

            // Explicit invalidation forces re-probe.
            handler.invalidateNasLeadCache(recId)
            val dto3 = handler.toCompanionDto(rec, precomputedRoots = roots, precomputedSmbConfig = smbConfig)
            assertEquals(2, dto3.partCount)
            assertEquals(2, probeCalls.get())

            // Advancing clock past TTL expires entry and re-probes.
            clockMs.addAndGet(61_000L)
            val dto4 = handler.toCompanionDto(rec, precomputedRoots = roots, precomputedSmbConfig = smbConfig)
            assertEquals(2, dto4.partCount)
            assertEquals(3, probeCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun toastNotifierBuildsSafeCrossOsCommandsAndAwaitsSynchronously() {
        val prevEnabled = WindowsToastNotifier.enabled
        val prevOs = WindowsToastNotifier.osOverrideForTest
        val prevRunner = WindowsToastNotifier.commandRunnerForTest
        try {
            val trickyTitle = "News \"Live\" \$(id) 'ok'"
            val trickyBody = "Recorded; rm -rf / & done"

            val winCmd = WindowsToastNotifier.buildNotificationCommand(
                os = WindowsToastNotifier.DesktopToastOs.WINDOWS,
                title = trickyTitle,
                body = trickyBody,
                aumid = "Dialbird",
            )
            assertNotNull(winCmd)
            assertEquals("powershell.exe", winCmd!!.args.first())
            assertEquals(trickyTitle, winCmd.env["DIALBIRD_TOAST_TITLE"])
            assertEquals(trickyBody, winCmd.env["DIALBIRD_TOAST_BODY"])

            val linuxCmd = WindowsToastNotifier.buildNotificationCommand(
                os = WindowsToastNotifier.DesktopToastOs.LINUX,
                title = trickyTitle,
                body = trickyBody,
            )
            assertNotNull(linuxCmd)
            assertEquals(listOf("notify-send", "--app-name=Dialbird", "--", trickyTitle, trickyBody), linuxCmd!!.args)

            val macCmd = WindowsToastNotifier.buildNotificationCommand(
                os = WindowsToastNotifier.DesktopToastOs.MACOS,
                title = trickyTitle,
                body = trickyBody,
            )
            assertNotNull(macCmd)
            assertEquals("/usr/bin/osascript", macCmd!!.args.first())
            assertFalse("Title must be passed via env, not AppleScript string", macCmd.args.any { it.contains("Live") })
            assertEquals(trickyTitle, macCmd.env["DIALBIRD_TOAST_TITLE"])
            assertEquals(trickyBody, macCmd.env["DIALBIRD_TOAST_BODY"])

            var capturedArgs: List<String>? = null
            WindowsToastNotifier.enabled = true
            WindowsToastNotifier.osOverrideForTest = WindowsToastNotifier.DesktopToastOs.LINUX
            WindowsToastNotifier.commandRunnerForTest = { args, _, _ ->
                capturedArgs = args
                true
            }
            assertTrue(WindowsToastNotifier.notifyAndAwait("Done", "Saved", timeoutMs = 1_500L))
            assertEquals(listOf("notify-send", "--app-name=Dialbird", "--", "Done", "Saved"), capturedArgs)
        } finally {
            WindowsToastNotifier.enabled = prevEnabled
            WindowsToastNotifier.osOverrideForTest = prevOs
            WindowsToastNotifier.commandRunnerForTest = prevRunner
        }
    }

    @Test
    fun dvrSchedulePlannerUnifiesTrimClampingAndOverlapConflictChecks() {
        val target = Recording(
            id = "rec-trim",
            channelId = "ch-1",
            sourceId = "src-1",
            channelTitle = "Ch 1",
            groupKey = "news",
            feedKey = "feed-1",
            title = "Show",
            startMs = 10_000L,
            endMs = 20_000L,
            prePaddingMinutes = 5,
            postPaddingMinutes = 5,
            status = Recording.SCHEDULED,
        )
        // Narrowing works; attempting to widen is clamped back to target bounds.
        val narrowed = computeClampedTrimWindow(
            target = target,
            trimStart = true,
            trimEnd = true,
            requestedStartMs = 12_000L,
            requestedEndMs = 25_000L,
            requestedPrePaddingMinutes = 2,
            requestedPostPaddingMinutes = 10,
        )
        assertEquals(12_000L, narrowed.startMs)
        assertEquals(20_000L, narrowed.endMs)
        assertEquals(2, narrowed.prePaddingMinutes)
        assertEquals(5, narrowed.postPaddingMinutes)
        assertFalse(narrowed.isEmpty)

        val collapsed = computeClampedTrimWindow(
            target = target,
            trimStart = true,
            trimEnd = true,
            requestedStartMs = 18_000L,
            requestedEndMs = 15_000L,
            requestedPrePaddingMinutes = 0,
            requestedPostPaddingMinutes = 0,
        )
        assertTrue(collapsed.isEmpty)

        val quota = DvrSchedulePlanner.ResolvedProviderQuota(
            accountKey = "acct-1",
            accountLimit = 1,
            sourceToAccountGroups = mapOf("src-1" to "acct-1", "src-2" to "acct-2"),
        )
        assertEquals(
            RecordingOverlapConflict.CHANNEL_OVERLAP,
            DvrSchedulePlanner.detectOverlapConflict(
                pendingRecordings = listOf(target),
                candidateRecordingId = "rec-new",
                candidateChannelId = "ch-1",
                windowStartMs = 15_000L,
                windowEndMs = 25_000L,
                quota = quota,
            ),
        )
        assertEquals(
            RecordingOverlapConflict.PROVIDER_QUOTA_EXCEEDED,
            DvrSchedulePlanner.detectOverlapConflict(
                pendingRecordings = listOf(target),
                candidateRecordingId = "rec-new",
                candidateChannelId = "ch-2",
                windowStartMs = 15_000L,
                windowEndMs = 25_000L,
                quota = quota,
            ),
        )
        assertNull(
            DvrSchedulePlanner.detectOverlapConflict(
                pendingRecordings = listOf(target),
                candidateRecordingId = "rec-new",
                candidateChannelId = "ch-2",
                windowStartMs = 20_000L,
                windowEndMs = 30_000L,
                quota = quota,
            ),
        )
        val highQuota = quota.copy(accountLimit = 10)
        assertEquals(
            RecordingOverlapConflict.DEVICE_LIMIT_EXCEEDED,
            DvrSchedulePlanner.detectOverlapConflict(
                pendingRecordings = listOf(target, target.copy(id = "rec-2", channelId = "ch-2")),
                candidateRecordingId = "rec-new",
                candidateChannelId = "ch-3",
                windowStartMs = 15_000L,
                windowEndMs = 25_000L,
                quota = highQuota,
                deviceLimit = 2,
            ),
        )
    }

    @Test
    fun macOsLaunchdSchedulerDiscoversLoadedOrphansWithoutPlistAndSchedulesDetachedSelfBootout() {
        val tempDir = Files.createTempDirectory("dialbird-390-mac-launchd-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val agentsDir = File(tempDir, "LaunchAgents").apply { mkdirs() }
            val scope = schedulerRootDigest(paths)
            val loadedOrphanLabel = "${MacOsLaunchdScheduler.LABEL_PREFIX}.$scope.rec_orphan_1"
            val recoveryLabel = "${MacOsLaunchdScheduler.LABEL_PREFIX}.$scope.recovery"
            val diskId = "rec_disk_2"
            File(agentsDir, "${MacOsLaunchdScheduler.LABEL_PREFIX}.$scope.$diskId.plist").writeText("<plist/>")

            val syncCommands = ArrayList<List<String>>()
            val detachedBootouts = ArrayList<Pair<String, String>>()
            val scheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = agentsDir,
                commandRunner = { cmd ->
                    syncCommands.add(cmd)
                    if (cmd == listOf("launchctl", "list")) {
                        Result.success(
                            "PID\tStatus\tLabel\n" +
                                "-\t0\t$loadedOrphanLabel\n" +
                                "123\t0\t$recoveryLabel\n" +
                                "-\t0\tcom.apple.Finder\n",
                        )
                    } else {
                        Result.success("OK")
                    }
                },
                domainTargetProvider = { "gui/501" },
            )
            scheduler.detachedSelfBootoutLauncher = { domain, label ->
                detachedBootouts.add(domain to label)
            }

            // Loaded job without a .plist file MUST still be discovered for bootout cleanup.
            val discovered = scheduler.listScheduledRecordingIds()
            assertEquals(setOf(diskId, "rec_orphan_1"), discovered)

            // Reuse requires both a live job and its durable plist, checked in one batch.
            syncCommands.clear()
            assertTrue(scheduler.reusableRecordingIds(discovered).isEmpty())
            assertEquals(listOf(listOf("launchctl", "list")), syncCommands)
            File(agentsDir, "$loadedOrphanLabel.plist").writeText("<plist/>")
            assertEquals(setOf("rec_orphan_1"), scheduler.reusableRecordingIds(discovered))

            // Self-cleanup must skip synchronous bootout while scheduling detached post-exit bootout.
            syncCommands.clear()
            scheduler.xpcServiceNameProvider = { loadedOrphanLabel }
            assertTrue(scheduler.cleanupCompletedRecordingPlist("rec_orphan_1"))
            assertTrue("Sync launchctl must not be called for self-bootout", syncCommands.isEmpty())
            assertEquals(listOf("gui/501" to loadedOrphanLabel), detachedBootouts)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
