package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Targeted regression and optimization tests for v3.5.4 DVR agent fixes (`DVR-01`..`DVR-12`, `DVR-OPT-01`..`03`).
 */
class V354DvrAgentHardeningAndOptTest {
    @Test
    fun portalCaptureMaterializesAndValidatesRequests() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-portal").toFile()
        try {
            val resolver = DvrStreamRequestResolver(WindowsPlatformPaths.detect(overrideRootDir = dir), false)
            val resolved = ResolvedPlaybackRequest("https://example.org/live", "test")
            val spec = ResolvedPlaybackRequest("stalker:id", "ua", resolvePortalLinkSuspend = { resolved })
            assertEquals(resolved, resolver.materializeForCapture(spec))
            assertTrue(runCatching { resolver.materializeForCapture(spec.copy(resolvePortalLinkSuspend = null)) }.isFailure)
            assertEquals(DvrStreamRequestResolver.normalizeChannelTitle("Cafe\u0301"), DvrStreamRequestResolver.normalizeChannelTitle("Caf\u00e9"))
            assertFalse(DvrStreamRequestResolver.normalizeChannelTitle("\u0915") == DvrStreamRequestResolver.normalizeChannelTitle("\u0915\u093e"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dvr01UnhandledExceptionAfterClaimFinalizesActiveRowAndCleansUp() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dvr01-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val now = System.currentTimeMillis()
            val recId = "rec_dvr01_boom"
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.recordingDao().insert(
                    Recording(
                        id = recId,
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Ch 1",
                        groupKey = "General",
                        feedKey = "feed-1",
                        title = "Crash Test",
                        startMs = now - 5_000L,
                        endMs = now + 60_000L,
                        status = Recording.SCHEDULED,
                        detail = "",
                        detailCode = RecordingDetailCodes.SCHEDULED,
                    ),
                )
            } finally {
                db.close()
            }
            WindowsRecordingStorage.saveCompanionStreamFallback(
                paths = paths,
                recordingId = recId,
                streamUrl = "https://203.0.113.10/live/stream.ts",
                userAgent = "TestUA",
                sourceId = "src-1",
            )

            val deletedTasks = CopyOnWriteArrayList<String>()
            val fakeScheduler = object : DesktopDvrScheduler {
                override fun recordingTaskName(recordingId: String, prefix: String): String = "\\Dialbird\\$prefix$recordingId"
                override fun logonRecoveryTaskName(): String = "\\Dialbird\\DVR_LogonRecovery"
                override fun scheduleRecordingTask(
                    recordingId: String,
                    startEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> = Result.success(taskName)

                override fun registerLogonRecoveryTask(): Result<String> = Result.success(logonRecoveryTaskName())
                override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
                override fun queryTaskExists(taskName: String): Boolean = false
                override fun deleteTask(taskName: String): Boolean {
                    deletedTasks.add(taskName)
                    return true
                }
            }

            val executor = WindowsDvrExecutor(paths = paths, lockRetryDelaysMs = emptyList())
            executor.beforeResolveRequestForTest = {
                throw IllegalStateException("Unexpected failure for https://user99:topSecretPass@203.0.113.10/live/1.ts")
            }
            val result = executor.executeRecording(recId, showToast = false, scheduler = fakeScheduler)

            assertFalse(result.success)
            assertEquals(Recording.FAILED, result.finalStatus)
            assertFalse("Secret password must be redacted from diagnostic", result.detail.contains("topSecretPass"))

            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val row = verifyDb.recordingDao().find(recId)
                assertNotNull(row)
                assertEquals("ACTIVE row must never be orphaned on unhandled exception", Recording.FAILED, row!!.status)
                assertEquals(RecordingDetailCodes.STREAM_ERROR, row.detailCode)
            } finally {
                verifyDb.close()
            }
            assertNull("Companion fallback must be cleaned up", WindowsRecordingStorage.readCompanionStreamFallback(paths, recId))
            assertTrue("Completed task artifact must be cleaned up", deletedTasks.any { it.endsWith(recId) })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr03MacOsLaunchdCleanupDeletesPlistAndLogsBeforeBootoutAndSkipsSelfBootout() {
        val tempDir = Files.createTempDirectory("dialbird-dvr03-mac-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val agentsDir = File(tempDir, "LaunchAgents").apply { mkdirs() }
            val commands = ArrayList<List<String>>()
            var plistExistedAtBootout = true
            var logsExistedAtBootout = true

            val recId = "rec_mac_cleanup_1"
            val scope = schedulerRootDigest(paths)
            val label = "${MacOsLaunchdScheduler.LABEL_PREFIX}.$scope.$recId"
            val plistFile = File(agentsDir, "$label.plist").apply { writeText("<plist/>") }
            val outLog = File(paths.dvrLogsDir, "$label.out.log").apply { writeText("stdout") }
            val errLog = File(paths.dvrLogsDir, "$label.err.log").apply { writeText("stderr") }

            val scheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = agentsDir,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    if ("bootout" in cmd) {
                        plistExistedAtBootout = plistFile.exists()
                        logsExistedAtBootout = outLog.exists() || errLog.exists()
                    }
                    Result.success("OK")
                },
                domainTargetProvider = { "gui/501" },
            )
            scheduler.xpcServiceNameProvider = { null }

            assertTrue(scheduler.cleanupCompletedRecordingPlist(recId))
            assertFalse("Plist must be deleted BEFORE bootout", plistExistedAtBootout)
            assertFalse("Launchd logs must be deleted BEFORE bootout", logsExistedAtBootout)
            assertTrue("Non-self cleanup still boots out job", commands.any { "bootout" in it })

            // Self-invocation (XPC_SERVICE_NAME == label): deletes plist + logs and skips synchronous bootout.
            commands.clear()
            plistFile.writeText("<plist/>")
            outLog.writeText("stdout")
            errLog.writeText("stderr")
            scheduler.xpcServiceNameProvider = { label }

            assertTrue(scheduler.cleanupCompletedRecordingPlist(recId))
            assertFalse("Plist must be deleted on self cleanup", plistFile.exists())
            assertFalse("Out log must be deleted on self cleanup", outLog.exists())
            assertFalse("Err log must be deleted on self cleanup", errLog.exists())
            assertTrue("Must skip synchronous self-bootout when XPC_SERVICE_NAME matches label", commands.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr05LegacyPerRecordingFallbackReadMigrationAndDeleteWorkCleanly() {
        val tempDir = Files.createTempDirectory("dialbird-dvr05-legacy-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val recId = "rec_legacy_1"
            val legacyDir = File(paths.dvrLogsDir, "companion-streams").apply { mkdirs() }
            val legacyFile = File(legacyDir, "$recId.json")

            // Seed a legacy encrypted per-recording file using the old key name.
            val legacyPayload = """{"streamUrl":"https://203.0.113.10/legacy.ts","userAgent":"LegacyUA","sourceId":"src-1"}"""
            DesktopCredentialStore(legacyFile).setExtraEpgUrl("companion_stream", legacyPayload)
            assertTrue(legacyFile.isFile)

            val readLegacy = WindowsRecordingStorage.readCompanionStreamFallback(paths, recId)
            assertNotNull("Legacy per-recording fallback must still be readable", readLegacy)
            assertEquals("https://203.0.113.10/legacy.ts", readLegacy!!.streamUrl)

            // Saving a new fallback migrates into the shared vault and deletes the legacy per-recording file.
            WindowsRecordingStorage.saveCompanionStreamFallback(
                paths = paths,
                recordingId = recId,
                streamUrl = "https://203.0.113.10/migrated.ts",
                userAgent = "NewUA",
                sourceId = "src-1",
            )
            assertFalse("Legacy file must be removed once migrated", legacyFile.exists())
            assertTrue(WindowsRecordingStorage.sharedCompanionVaultFile(paths).isFile)
            assertEquals("https://203.0.113.10/migrated.ts", WindowsRecordingStorage.readCompanionStreamFallback(paths, recId)?.streamUrl)

            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recId)
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, recId))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr06AuthLimiterRejectsMissingOrInvalidBearerBeforeDecryptingPairedClients() {
        val tempDir = Files.createTempDirectory("dialbird-dvr06-auth-").toFile()
        try {
            val tlsKeys = File(tempDir, "tls-keys.vault")
            val corruptedPairedClients = File(tempDir, "paired-clients.vault").apply {
                // Corrupt vault payload so listPairedClients() throws IllegalStateException if invoked!
                writeText("""{"version":1,"ciphertextBase64":"NOT_VALID_BASE64!!!"}""", Charsets.UTF_8)
            }
            val keyStore = WindowsTlsKeyStore(tlsKeysFile = tlsKeys, pairedClientsFile = corruptedPairedClients)
            val limiter = CompanionAuthLimiter(
                tlsKeyStore = keyStore,
                json = Json { ignoreUnknownKeys = true },
                nowMsProvider = { 1_000_000L },
                serverFingerprintProvider = { "AA:BB" },
            )

            assertFalse(limiter.isAuthorized(emptyMap(), null))
            assertFalse(limiter.isAuthorized(mapOf("authorization" to "Basic dXNlcjpwYXNz"), null))
            assertFalse(limiter.isAuthorized(mapOf("authorization" to "Bearer   "), null))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr08ApplyPaddingFalseRejectsPastWindowAndExecutionTimeLimitAvoidsOverflow() = runBlocking {
        // 1. WindowsTaskScheduler.recordingExecutionTimeLimit overflow protection
        val hugeLimit = WindowsTaskScheduler.recordingExecutionTimeLimit(1_000L, Long.MAX_VALUE)
        assertTrue("Expected positive PT...M limit, got $hugeLimit", hugeLimit.startsWith("PT") && hugeLimit.endsWith("M"))
        val hugeMins = hugeLimit.removePrefix("PT").removeSuffix("M").toLong()
        assertTrue("Expected clamped positive minutes, got $hugeMins", hugeMins in 60L..20_000L)

        val negBoundaryLimit = WindowsTaskScheduler.recordingExecutionTimeLimit(-10_000L, Long.MAX_VALUE)
        assertEquals(hugeLimit, negBoundaryLimit)

        val pastLimit = WindowsTaskScheduler.recordingExecutionTimeLimit(5_000L, 1_000L)
        assertEquals("PT60M", pastLimit)

        // 2. CompanionScheduleHandler rejects past window with 400 WINDOW_ENDED even when applyPadding == false
        val tempDir = Files.createTempDirectory("dialbird-dvr08-").toFile()
        val clockMs = AtomicLong(10_000_000L)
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
            seedCompanionOwner(paths)
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "Source 1",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-1",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/1.ts",
                            canonicalKey = "ch1",
                            title = "Ch 1",
                            rawGroup = "News",
                            bucket = "News",
                        ),
                    ),
                )
            } finally {
                db.close()
            }

            val port = server.start()
            val base = "https://127.0.0.1:$port"
            val client = createPinnedClient(server.fingerprint)
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            val pastPayload = """
                {
                  "id": "rec_past_nopad",
                  "channelId": "ch-1",
                  "sourceId": "src-1",
                  "title": "Ended Show",
                  "startMs": ${clockMs.get() - 120_000L},
                  "endMs": ${clockMs.get() - 1_000L},
                  "applyPadding": false
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(pastPayload.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(400, resp.code)
                val body = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(DvrScheduleErrorReason.WINDOW_ENDED.name, body["code"]?.jsonPrimitive?.content)
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr09DesktopSchedulerProcessRunnerPreservesInterruptFlag() {
        val javaHome = System.getProperty("java.home")
        val javaBin = File(javaHome, "bin/java.exe").takeIf { it.isFile }
            ?: File(javaHome, "bin/java")
        val cp = System.getProperty("java.class.path")
        val cmd = listOf(javaBin.absolutePath, "-cp", cp, FfmpegChildSimMain::class.java.name, "sleep_open_stdout")

        val started = CountDownLatch(1)
        val interruptedAfterRun = AtomicBoolean(false)
        val resultRef = AtomicReference<Result<String>?>(null)

        val worker = Thread {
            started.countDown()
            resultRef.set(
                DesktopSchedulerProcessRunner.run(
                    cmd = cmd,
                    toolLabel = "interrupt-test",
                    timeoutSeconds = 30L,
                ),
            )
            interruptedAfterRun.set(Thread.currentThread().isInterrupted)
        }.apply {
            isDaemon = true
            start()
        }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(200L)
        worker.interrupt()
        worker.join(5_000L)

        assertFalse("Worker thread must finish promptly after interrupt", worker.isAlive)
        assertTrue("Result must fail on interruption", resultRef.get()?.isFailure == true)
        assertTrue("Thread interrupt flag must remain set after runner catches InterruptedException", interruptedAfterRun.get())
    }

    @Test
    fun dvr10WindowsTaskSchedulerListQueriesDialbirdFolderSpecifically() {
        val tempDir = Files.createTempDirectory("dialbird-dvr10-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val scope = schedulerRootDigest(paths, legacy = true)
            val capturedCmds = ArrayList<List<String>>()
            val scheduler = WindowsTaskScheduler(
                paths = paths,
                commandRunner = { cmd ->
                    capturedCmds.add(cmd)
                    Result.success("\"\\Dialbird\\$scope\\DVR_rec_42\",\"12/5/2026 10:00:00 AM\",\"Ready\"")
                },
            )
            val ids = scheduler.listScheduledRecordingIds()
            assertEquals(setOf("rec_42"), ids)
            assertEquals(1, capturedCmds.size)
            val cmd = capturedCmds.single()
            assertTrue("Expected /TN flag in query command: $cmd", "/TN" in cmd)
            assertEquals("\\Dialbird\\$scope\\", cmd[cmd.indexOf("/TN") + 1])
            assertTrue("Expected CSV format in query command: $cmd", "CSV" in cmd)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr11StrictHttpsPrefChangeTriggersRegistrarAndLoopbackClientDisablesRedirects() {
        val tempDir = Files.createTempDirectory("dialbird-dvr11-").toFile()
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            prefs.edit(commit = true) { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, false) }

            val store = InMemorySecretStore()
            val registrar = AgentConfiguredSecretsRegistrar(
                provider = store,
                prefs = prefs,
                vaultStamp = { "unchanged-vault-stamp" },
            )
            assertTrue("Initial registerIfChanged must register", registrar.registerIfChanged())
            assertFalse(StreamUrlResolver.isStrictHttpsCredentialsEnabled())
            assertFalse("Unchanged vault + unchanged pref must not re-register", registrar.registerIfChanged())

            prefs.edit(commit = true) { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, true) }
            assertTrue("Toggling strict_https_credentials must trigger re-registration", registrar.registerIfChanged())
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())
            assertFalse("Subsequent unchanged poll must not re-register", registrar.registerIfChanged())

            assertFalse("loopbackHttpClient must disable automatic redirects", WindowsDvrExecutor.loopbackHttpClient.followRedirects)
            assertFalse("loopbackHttpClient must disable automatic SSL redirects", WindowsDvrExecutor.loopbackHttpClient.followSslRedirects)
            assertEquals("loopbackHttpClient must bypass the system proxy", java.net.Proxy.NO_PROXY, WindowsDvrExecutor.loopbackHttpClient.proxy)
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvr12PruneStaleLocksFallbacksAndLaunchdLogsPreservesActiveEntries() {
        val tempDir = Files.createTempDirectory("dialbird-dvr12-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()

            // 1. Stale vs held/pending .lock files
            val heldLock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_held")
            assertNotNull(heldLock)
            val pendingLockFile = WindowsRecordingStorage.lockFileForRecording(paths, "rec_pending").apply { writeText("") }
            val staleLockFile = WindowsRecordingStorage.lockFileForRecording(paths, "rec_stale").apply { writeText("") }
            try {
                val prunedLocks = WindowsRecordingStorage.pruneStaleRecordingLocks(paths, setOf("rec_pending"))
                assertEquals(1, prunedLocks)
                assertFalse("Stale unheld lock must be deleted", staleLockFile.exists())
                assertTrue("Pending lock must be kept", pendingLockFile.exists())
                assertTrue("Held lock must be kept", WindowsRecordingStorage.lockFileForRecording(paths, "rec_held").exists())
            } finally {
                heldLock?.close()
            }

            // 2. Stale vs active companion stream fallbacks
            WindowsRecordingStorage.saveCompanionStreamFallback(paths, "rec_keep", "https://203.0.113.10/keep.ts", "UA")
            WindowsRecordingStorage.saveCompanionStreamFallback(paths, "rec_old", "https://203.0.113.10/old.ts", "UA")
            val prunedFallbacks = WindowsRecordingStorage.pruneStaleCompanionFallbacks(paths, setOf("rec_keep"))
            assertEquals(1, prunedFallbacks)
            assertNotNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, "rec_keep"))
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, "rec_old"))

            // 3. Stale vs active vs recovery launchd logs
            val macScope = schedulerRootDigest(paths)
            val staleOut = File(paths.dvrLogsDir, "${MacOsLaunchdScheduler.LABEL_PREFIX}.$macScope.rec_old.out.log").apply { writeText("old") }
            val staleErr = File(paths.dvrLogsDir, "${MacOsLaunchdScheduler.LABEL_PREFIX}.$macScope.rec_old.err.log").apply { writeText("old") }
            val activeOut = File(paths.dvrLogsDir, "${MacOsLaunchdScheduler.LABEL_PREFIX}.$macScope.rec_keep.out.log").apply { writeText("keep") }
            val recovOut = File(paths.dvrLogsDir, "${MacOsLaunchdScheduler.LABEL_PREFIX}.$macScope.recovery.out.log").apply { writeText("recov") }
            val macScheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = File(tempDir, "LaunchAgents"),
                commandRunner = { Result.success("OK") },
            )
            val prunedLogs = macScheduler.pruneStaleLaunchdLogs(setOf("rec_keep"))
            assertEquals(2, prunedLogs)
            assertFalse(staleOut.exists())
            assertFalse(staleErr.exists())
            assertTrue(activeOut.exists())
            assertTrue("Recovery launchd log must never be pruned", recovOut.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvrOpt02LocalMediaBytesWalkFileTreeCachesTerminalAndInvalidatesOnDelete() {
        val tempDir = Files.createTempDirectory("dialbird-opt02-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val recId = "rec_opt02_complete"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val partFile = File(recDir, "part_001.ts").apply { writeBytes(ByteArray(32_768) { 0x47 }) }

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "Ch 1",
                groupKey = "General",
                feedKey = "feed-1",
                title = "Completed Show",
                startMs = 1_000L,
                endMs = 2_000L,
                status = Recording.COMPLETE,
                safDocumentUri = recDir.toURI().toString(),
            )
            assertEquals(32_768L, WindowsRecordingStorage.localMediaBytes(rec, paths, prefs))
            // Second read hits terminal cache.
            assertEquals(32_768L, WindowsRecordingStorage.localMediaBytes(rec, paths, prefs))

            // Deleting local media invalidates cache.
            assertTrue(WindowsRecordingStorage.deleteLocalMediaResult(rec, paths, prefs))
            assertFalse(partFile.exists())
            assertEquals(0L, WindowsRecordingStorage.localMediaBytes(rec, paths, prefs))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dvrOpt03CompanionServerPreservesDbOverrideAndVaultStamperSkipsHashingUnchangedOldFile() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-opt03-").toFile()
        try {
            // 1. CompanionServer with dbOverride does not close caller-owned DB on close()
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val sharedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val server = LanDvrCompanionServer(
                    paths = paths,
                    bindAddress = InetAddress.getByName("127.0.0.1"),
                    requestedPort = 0,
                    allowLoopback = true,
                    scheduleWindowsTasks = false,
                    dbOverride = sharedDb,
                )
                server.start()
                server.close()

                // Caller-owned DB must still be open and usable after server.close().
                val profiles = sharedDb.userProfileDao().getAll()
                assertTrue("Caller-owned DB must remain open after server.close()", profiles.isNotEmpty())
            } finally {
                sharedDb.close()
            }

            // 2. CachedVaultFileStamper avoids re-hashing unchanged files older than RECENT_MTIME_HASH_WINDOW_MS
            val vaultFile = File(tempDir, "vault.json").apply { writeText("initial-vault-bytes", Charsets.UTF_8) }
            val oldMtime = 1_700_000_000_000L
            assertTrue(vaultFile.setLastModified(oldMtime))
            val nowMs = AtomicLong(oldMtime + 60_000L)
            val stamper = AgentConfiguredSecretsRegistrar.CachedVaultFileStamper(
                file = vaultFile,
                nowMsProvider = { nowMs.get() },
            )

            val stamp1 = stamper.currentStamp()
            assertNotNull(stamp1)
            assertEquals(1, stamper.hashComputeCount)

            val stamp2 = stamper.currentStamp()
            assertEquals(stamp1, stamp2)
            assertEquals("Unchanged old vault file must not be re-hashed on repeated polls", 1, stamper.hashComputeCount)

            // Updating file length/mtime triggers a fresh hash.
            vaultFile.writeText("updated-vault-bytes-longer", Charsets.UTF_8)
            assertTrue(vaultFile.setLastModified(oldMtime + 10_000L))
            val stamp3 = stamper.currentStamp()
            assertNotNull(stamp3)
            assertEquals(2, stamper.hashComputeCount)
            assertFalse(stamp1 == stamp3)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h05_agentConfiguredSecretsRegistrarHydratesAndTracksDohPrefs() {
        val prefs = com.dialbird.app.data.config.InMemoryPreferencesStore()
        val secretStore = com.dialbird.app.data.config.InMemorySecretStore()
        try {
            com.dialbird.app.data.ingest.PublicDohResolver.configure(enabled = false, providerId = "cloudflare")
            prefs.edit {
                putBoolean(com.dialbird.app.data.config.UxPreferenceKeys.KEY_DOH_ENABLED, true)
                putString(com.dialbird.app.data.config.UxPreferenceKeys.KEY_DOH_PROVIDER, "google")
            }
            val registrar = AgentConfiguredSecretsRegistrar(provider = secretStore, prefs = prefs)
            assertTrue(registrar.registerIfChanged())
            assertTrue(com.dialbird.app.data.ingest.PublicDohResolver.isEnabled())
            assertEquals("google", com.dialbird.app.data.ingest.PublicDohResolver.currentProvider().id)
            // Unchanged prefs -> no-op
            assertFalse(registrar.registerIfChanged())

            // Changing DoH setting updates stamp and re-hydrates immediately
            prefs.edit {
                putBoolean(com.dialbird.app.data.config.UxPreferenceKeys.KEY_DOH_ENABLED, false)
            }
            assertTrue(registrar.registerIfChanged())
            assertFalse(com.dialbird.app.data.ingest.PublicDohResolver.isEnabled())
        } finally {
            com.dialbird.app.data.ingest.PublicDohResolver.configure(enabled = false, providerId = "cloudflare")
        }
    }

    @Test
    fun m99_unicodeTitleNormalizationAndAmbiguityGuard() = runBlocking {
        assertFalse(
            DvrStreamRequestResolver.normalizeChannelTitle("Россия 1") ==
                DvrStreamRequestResolver.normalizeChannelTitle("Беларусь 1"),
        )
        assertFalse(
            DvrStreamRequestResolver.normalizeChannelTitle("Canal+") ==
                DvrStreamRequestResolver.normalizeChannelTitle("Canal"),
        )

        val tempDir = Files.createTempDirectory("dialbird-m99-test-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(tempDir.resolve("dialbird.db"))
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Provider 1",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-amb-1",
                        sourceId = "src-1",
                        streamRef = "http://203.0.113.10/1.ts",
                        canonicalKey = "canon-a",
                        title = "Sport-1!",
                    ),
                    ChannelEntity(
                        channelId = "ch-amb-2",
                        sourceId = "src-1",
                        streamRef = "http://203.0.113.10/2.ts",
                        canonicalKey = "canon-b",
                        title = "Sport 1?",
                    ),
                    ChannelEntity(
                        channelId = "ch-dup-1",
                        sourceId = "src-1",
                        streamRef = "http://203.0.113.10/3.ts",
                        canonicalKey = "canon-same",
                        title = "News-24!",
                    ),
                    ChannelEntity(
                        channelId = "ch-dup-2",
                        sourceId = "src-1",
                        streamRef = "http://203.0.113.10/4.ts",
                        canonicalKey = "canon-same",
                        title = "News 24?",
                    ),
                ),
            )
            val ambRec = Recording(
                id = "r-amb",
                channelId = "missing-id",
                sourceId = "src-1",
                channelTitle = "Sport 1",
                groupKey = "sports",
                feedKey = "",
                title = "Game",
                startMs = 1_000L,
                endMs = 2_000L,
            )
            val resolver = DvrStreamRequestResolver(
                paths = WindowsPlatformPaths.detect(overrideRootDir = tempDir),
                allowLoopbackStreams = false,
            )
            assertEquals(null, resolver.resolveMatchedChannel(ambRec, db) { true })

            db.channelDao().insertBatch(listOf(
                ChannelEntity("exact-a", "src-1", "a", title = "Shared", canonicalKey = "a"),
                ChannelEntity("exact-b", "src-1", "b", title = "Shared", canonicalKey = "b"),
            ))
            assertEquals(null, resolver.resolveMatchedChannel(ambRec.copy(channelTitle = "Shared"), db) { true })
            val recycled = ambRec.copy(channelId = "ch-amb-1", feedKey = "canon-same")
            assertEquals(null, resolver.resolveMatchedChannel(recycled, db) { false })
            assertEquals("canon-same", resolver.resolveMatchedChannel(recycled, db) { true }?.canonicalKey)
            assertEquals(null, resolver.resolveMatchedChannel(recycled.copy(feedKey = "gone", channelTitle = "News 24"), db) { true })
            db.channelDao().insertBatch(listOf(
                ChannelEntity("ch-tagged", "src-1", "uk", title = "UK: BBC One", canonicalKey = "lin:BBC ONE@UK"),
                ChannelEntity("ch-untagged", "src-1", "us", title = "BBC One", canonicalKey = "lin:BBC ONE"),
            ))
            val storedBeforeSuffix = ambRec.copy(channelId = "ch-tagged", feedKey = "lin:BBC ONE")
            assertEquals("ch-tagged", resolver.resolveMatchedChannel(storedBeforeSuffix, db) { true }?.channelId)
            assertEquals(null, resolver.resolveMatchedChannel(storedBeforeSuffix.copy(feedKey = "lin:ITV"), db) { true })
            val sameCanonRec = ambRec.copy(id = "r-same", channelTitle = "News 24")
            assertEquals("ch-dup-1", resolver.resolveMatchedChannel(sameCanonRec, db) { true }?.channelId)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h12_stalkerPortalResolveRequestFailoverAndBackupSourcePersistence() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h12-stalker-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore(paths.asDesktopPaths())
        seedCompanionOwner(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val primarySecrets = SourceSecrets(
                portalUrl = "https://portal1.example.invalid/portal.php",
                portalMac = "00:1A:79:11:22:33",
            )
            val backupSecrets = SourceSecrets(
                portalUrl = "https://portal2.example.invalid/portal.php",
                portalMac = "00:1A:79:44:55:66",
            )
            creds.setSecrets("src-stalker-primary", primarySecrets)
            creds.setSecrets("src-stalker-backup", backupSecrets)

            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-stalker-primary",
                    name = "Stalker Primary",
                    sourceType = SourceType.STALKER.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 1,
                    enabled = true,
                ),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-stalker-backup",
                    name = "Stalker Backup",
                    sourceType = SourceType.STALKER.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 1,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-stalker-1",
                        sourceId = "src-stalker-primary",
                        streamRef = "ffrt http://portal1.example.invalid/ch/101",
                        canonicalKey = "sports-hd",
                        title = "Sports HD",
                    ),
                    ChannelEntity(
                        channelId = "ch-stalker-2",
                        sourceId = "src-stalker-backup",
                        streamRef = "ffrt http://portal2.example.invalid/ch/202",
                        canonicalKey = "sports-hd",
                        title = "Sports HD",
                    ),
                ),
            )

            val portalOkHttp = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val action = req.url.queryParameter("action")
                val body = when (action) {
                    "handshake" -> """{"js":{"token":"tok-$host"}}"""
                    "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                    "create_link" -> {
                        val streamUrl = if (host == "portal1.example.invalid") {
                            "ffmpeg https://203.0.113.10/stalker-primary.ts"
                        } else {
                            "ffmpeg https://203.0.113.20/stalker-backup.ts"
                        }
                        """{"js":{"cmd":"$streamUrl"}}"""
                    }
                    else -> error("Unexpected Stalker action: $action")
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val portalHttpClient = IptvHttpClient(portalOkHttp)
            StalkerPortal.getOrCreateSharedSession(
                cacheKey = "src-stalker-primary",
                secrets = primarySecrets,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                httpClient = portalHttpClient,
            )
            StalkerPortal.getOrCreateSharedSession(
                cacheKey = "src-stalker-backup",
                secrets = backupSecrets,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                httpClient = portalHttpClient,
            )

            val now = System.currentTimeMillis()
            // 1. Direct DvrStreamRequestResolver.resolveRequest() + backupProvider() + deferred backupAccepted()
            val directRec = Recording(
                id = "rec_h12_direct",
                channelId = "ch-stalker-1",
                sourceId = "src-stalker-primary",
                channelTitle = "Sports HD",
                groupKey = "Sports",
                feedKey = "sports-hd",
                title = "Championship Live",
                startMs = now - 5_000L,
                endMs = now + 60_000L,
                status = Recording.ACTIVE,
            )
            db.recordingDao().insert(directRec)

            val resolver = DvrStreamRequestResolver(paths = paths, allowLoopbackStreams = false)
            val resolved = resolver.resolveRequest(directRec, db, creds, prefs) {}
            assertNotNull(resolved)
            assertEquals("https://203.0.113.10/stalker-primary.ts", resolved!!.primary.url)
            assertEquals("src-stalker-primary", db.recordingDao().find(directRec.id)!!.sourceId)

            val backupReq = resolved.backupProvider()
            assertNotNull("Backup Stalker source must materialize through backupProvider()", backupReq)
            assertEquals("https://203.0.113.20/stalker-backup.ts", backupReq!!.url)
            assertEquals(
                "Active sourceId must not switch before backupAccepted() confirms failover",
                "src-stalker-primary",
                db.recordingDao().find(directRec.id)!!.sourceId,
            )
            resolved.backupAccepted()
            assertEquals("src-stalker-backup", db.recordingDao().find(directRec.id)!!.sourceId)

            // Clean up direct test row so it does not occupy backup quota for the executor run.
            assertEquals(1, db.recordingDao().transition(directRec.id, Recording.ACTIVE, Recording.COMPLETE))
            assertEquals(1, db.recordingDao().deleteIdle(directRec.id))

            // 2. End-to-end WindowsDvrExecutor capture: primary Stalker 404 -> backup Stalker 200 TS -> sourceId persisted
            val execRecId = "rec_h12_exec"
            db.recordingDao().insert(
                Recording(
                    id = execRecId,
                    channelId = "ch-stalker-1",
                    sourceId = "src-stalker-primary",
                    channelTitle = "Sports HD",
                    groupKey = "Sports",
                    feedKey = "sports-hd",
                    title = "Championship Live",
                    startMs = now - 500L,
                    endMs = now + 20_000L,
                    status = Recording.SCHEDULED,
                    detailCode = RecordingDetailCodes.SCHEDULED,
                ),
            )

            val validTs = ByteArray(188 * 20).apply {
                for (i in indices step 188) this[i] = 0x47
            }
            val visitedStreamUrls = CopyOnWriteArrayList<String>()
            val captureClient = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                visitedStreamUrls.add(url)
                if (url == "https://203.0.113.10/stalker-primary.ts") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(validTs.toResponseBody("video/mp2t".toMediaType()))
                        .build()
                }
            }.build()

            val fakeScheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = false).apply {
                httpClientOverrideForTest = captureClient
            }
            val execJob = async(Dispatchers.IO) {
                executor.executeRecording(execRecId, showToast = false, scheduler = fakeScheduler, dbOverride = db)
            }
            val targetDir = paths.dvrRecordingDir(execRecId)
            withTimeout(15_000L) {
                while (!execJob.isCompleted) {
                    val bytesOnDisk = targetDir.walkTopDown().sumOf { if (it.isFile) it.length() else 0L }
                    if (bytesOnDisk >= Recording.MIN_VALID_TS_BYTES) break
                    delay(30L)
                }
            }
            if (!execJob.isCompleted) executor.stopRecordingCapture(execRecId)
            val execResult = execJob.await()

            assertTrue("Expected backup capture to succeed: ${execResult.detail}", execResult.success)
            assertEquals(
                listOf("https://203.0.113.10/stalker-primary.ts", "https://203.0.113.20/stalker-backup.ts"),
                visitedStreamUrls.distinct(),
            )
            val saved = db.recordingDao().find(execRecId)!!
            assertEquals("WindowsDvrExecutor must persist backup sourceId via backupAccepted()", "src-stalker-backup", saved.sourceId)
            assertTrue("failoverCount must be >= 1", saved.failoverCount >= 1)
            assertTrue(saved.status == Recording.COMPLETE || saved.status == Recording.PARTIAL)
        } finally {
            StalkerPortal.clearSharedSessions()
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun h13_companionCancelThenDeleteWritesDismissedTombstoneAndBlocksAutoDvrReschedule() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-h13-dismiss-").toFile()
        val nowMs = System.currentTimeMillis()
        val clockMs = AtomicLong(nowMs)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths).apply {
            edit(commit = true) { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true) }
        }
        seedCompanionOwner(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
            nowMsProvider = { clockMs.get() },
            dbOverride = db,
        )
        val taskScheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        val scheduler = WindowsRecordingScheduler(
            paths = paths,
            prefs = prefs,
            smbSecretStore = DesktopCredentialStore(paths.asDesktopPaths()),
            dbProvider = { db },
            scheduler = taskScheduler,
            registerWindowsTasks = false,
        )
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Source 1",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-1",
                        sourceId = "src-1",
                        streamRef = "http://203.0.113.10/live/news.ts",
                        canonicalKey = "news1",
                        title = "News 1",
                        tvgIdLower = "news.tv",
                    ),
                ),
            )
            val nowSec = nowMs / 1000L
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "news.tv",
                        startEpochSec = nowSec + 3_600L,
                        endEpochSec = nowSec + 5_400L,
                        title = "Evening News",
                    ),
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "news.tv",
                        startEpochSec = nowSec + 10_800L,
                        endEpochSec = nowSec + 12_600L,
                        title = "Late News",
                    ),
                ),
            )
            db.autoDvrRuleDao().upsert(
                AutoDvrRuleEntity(
                    id = "rule-news",
                    label = "News",
                    ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                    matchQuery = "News",
                    channelId = "ch-1",
                ),
            )

            val evaluator = DaemonAutoDvrEvaluator(
                paths = paths,
                prefs = prefs,
                db = db,
                scheduleFn = scheduler::scheduleAutoDvrRecording,
                nowMs = { clockMs.get() },
            )

            // 1. Initial Auto-DVR pass schedules both future airings.
            val firstPass = evaluator.evaluateOnce()
            assertNotNull(firstPass)
            val allScheduled = db.recordingDao().getAll().sortedBy { it.startMs }
            assertEquals(2, allScheduled.size)
            val companionRec = allScheduled[0]
            val localSchedulerRec = allScheduled[1]

            // 2. Companion /cancel transitions SCHEDULED -> FAILED + STOPPED_BY_USER, then DELETE must write DISMISSED.
            val port = server.start()
            val base = "https://127.0.0.1:$port"
            val client = createPinnedClient(server.fingerprint)
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/${companionRec.id}/cancel")
                    .header("Authorization", "Bearer $bearer")
                    .post("".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp -> assertEquals(200, resp.code) }

            val afterCancel = db.recordingDao().find(companionRec.id)!!
            assertEquals(Recording.FAILED, afterCancel.status)
            assertEquals(RecordingDetailCodes.STOPPED_BY_USER, afterCancel.detailCode)

            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/${companionRec.id}")
                    .header("Authorization", "Bearer $bearer")
                    .delete()
                    .build(),
            ).execute().use { resp -> assertEquals(200, resp.code) }

            val afterCompanionDelete = db.recordingDao().find(companionRec.id)
            assertNotNull("Future FAILED+STOPPED_BY_USER delete must keep DISMISSED tombstone", afterCompanionDelete)
            assertEquals(Recording.DISMISSED, afterCompanionDelete!!.status)
            assertTrue("DISMISSED row must be hidden from getAll()", db.recordingDao().getAll().none { it.id == companionRec.id })
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings")
                    .header("Authorization", "Bearer $bearer")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val listedIds = Json.parseToJsonElement(resp.body!!.string()).jsonArray.map {
                    it.jsonObject["id"]!!.jsonPrimitive.content
                }
                assertFalse("Companion listing must hide DISMISSED row", companionRec.id in listedIds)
            }

            // 3. WindowsRecordingScheduler stopRecordingService + removeRecording also writes DISMISSED tombstone.
            scheduler.stopRecordingService(localSchedulerRec.id)
            val afterLocalCancel = withTimeout(5_000L) {
                while (true) {
                    val row = db.recordingDao().find(localSchedulerRec.id)
                    if (row?.status == Recording.FAILED) return@withTimeout row
                    delay(20L)
                }
                error("unreachable")
            }
            assertEquals(RecordingDetailCodes.STOPPED_BY_USER, afterLocalCancel.detailCode)
            assertEquals(RecordingRemoveResult.Removed, scheduler.removeRecording(afterLocalCancel, forceRemoveRowOnly = false))
            assertEquals(Recording.DISMISSED, db.recordingDao().find(localSchedulerRec.id)?.status)

            // 4. Subsequent DaemonAutoDvrEvaluator pass must NOT re-schedule either dismissed airing.
            val secondPass = evaluator.evaluateOnce()
            assertEquals(0, secondPass?.scheduledCount ?: 0)
            assertTrue("Auto-DVR must not re-schedule dismissed airings", db.recordingDao().getAll().isEmpty())

            // 5. Deleting an expired FAILED+STOPPED_BY_USER row (endMs <= now) removes the row instead of tombstoning.
            val expiredId = "rec_h13_expired"
            db.recordingDao().insert(
                Recording(
                    id = expiredId,
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News 1",
                    groupKey = "News",
                    feedKey = "news1",
                    title = "Old News",
                    startMs = nowMs - 120_000L,
                    endMs = nowMs - 60_000L,
                    status = Recording.FAILED,
                    detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                ),
            )
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$expiredId")
                    .header("Authorization", "Bearer $bearer")
                    .delete()
                    .build(),
            ).execute().use { resp -> assertEquals(200, resp.code) }
            assertNull("Expired FAILED+STOPPED_BY_USER row must be deleted cleanly", db.recordingDao().find(expiredId))
        } finally {
            scheduler.close()
            server.close()
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
