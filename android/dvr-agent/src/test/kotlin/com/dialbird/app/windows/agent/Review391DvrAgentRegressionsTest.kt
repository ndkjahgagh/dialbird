package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.forgetCachedCompanionServerIdentity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.vm.core.DvrScheduleUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Dialbird 3.9.1 adversarial review regression tests (`REG-01`, `DSK-7`, `DSK-9`, `DSK-10`,
 * `DSK-20`, `DSK-22`, `DSK-23`, `DSK-33`).
 */
class Review391DvrAgentRegressionsTest {

    private fun sampleSource(id: String = "src-1", maxConnections: Int = 2) = PlaylistSourceEntity(
        id = id,
        name = "Test Source",
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        maxConnections = maxConnections,
        enabled = true,
    )

    private fun sampleRecording(
        id: String,
        channelId: String = "ch-1",
        startMs: Long,
        endMs: Long,
        status: String = Recording.SCHEDULED,
        prePaddingMinutes: Int = 0,
        postPaddingMinutes: Int = 0,
        safDocumentUri: String? = null,
        smbRelativePath: String? = null,
        smbTargetId: String? = null,
    ) = Recording(
        id = id,
        channelId = channelId,
        sourceId = "src-1",
        channelTitle = "News HD",
        groupKey = "news",
        feedKey = "news-hd",
        title = "Evening News",
        startMs = startMs,
        endMs = endMs,
        status = status,
        prePaddingMinutes = prePaddingMinutes,
        postPaddingMinutes = postPaddingMinutes,
        detailCode = RecordingDetailCodes.SCHEDULED,
        safDocumentUri = safDocumentUri,
        smbRelativePath = smbRelativePath,
        smbTargetId = smbTargetId,
    )

    // ---- DSK-9: Concurrent scheduleInternal serialization & trimmed-neighbor in-progress guards ----------

    @Test
    fun windowsRecordingSchedulerSerializesConcurrentCallsAndGuardsTrimmedNeighbors() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dsk9-sched-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true, dvrRecordings = true))
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)

        val activeCalls = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)
        val scheduledIds = CopyOnWriteArrayList<String>()
        val inProgressObserved = ConcurrentHashMap<String, Boolean>()
        val firstCallerInsideOsScheduler = CountDownLatch(1)
        val releaseFirstCaller = CountDownLatch(1)
        val failNextSchedule = AtomicBoolean(false)

        val fakeScheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String): String = "$prefix$recordingId"
            override fun logonRecoveryTaskName(): String = "DVR_Recovery"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> {
                val concurrency = activeCalls.incrementAndGet()
                maxConcurrentCalls.accumulateAndGet(concurrency, ::maxOf)
                try {
                    scheduledIds.add(recordingId)
                    inProgressObserved["$recordingId:self"] = DvrSchedulePlanner.isScheduleInProgress(recordingId)
                    if (recordingId == "rec_neighbor") {
                        inProgressObserved["neighbor_during_rearm"] = DvrSchedulePlanner.isScheduleInProgress("rec_neighbor")
                        inProgressObserved["new1_during_rearm"] = DvrSchedulePlanner.isScheduleInProgress("rec_new_1")
                        if (!failNextSchedule.get()) {
                            firstCallerInsideOsScheduler.countDown()
                            assertTrue(releaseFirstCaller.await(5, TimeUnit.SECONDS))
                        }
                    }
                    return if (failNextSchedule.get() && recordingId == "rec_new_fail") {
                        Result.failure(IllegalStateException("simulated OS task registration failure"))
                    } else {
                        Result.success(taskName)
                    }
                } finally {
                    activeCalls.decrementAndGet()
                }
            }

            override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
            override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = false
            override fun deleteTask(taskName: String): Boolean = true
        }

        val schedulerService = WindowsRecordingScheduler(
            paths = paths,
            prefs = prefs,
            smbSecretStore = InMemorySecretStore(),
            dbProvider = { db },
            scheduler = fakeScheduler,
            registerWindowsTasks = true,
        )
        try {
            db.playlistSourceDao().upsert(sampleSource(maxConnections = 2))
            val baseStart = System.currentTimeMillis() + 3_600_000L
            val neighbor = sampleRecording(
                id = "rec_neighbor",
                channelId = "ch-1",
                startMs = baseStart,
                endMs = baseStart + 3_600_000L,
                prePaddingMinutes = 5,
                postPaddingMinutes = 5,
            )
            db.recordingDao().upsert(neighbor)

            val newRec1 = sampleRecording(
                id = "rec_new_1",
                channelId = "ch-1",
                startMs = baseStart - 1_800_000L,
                endMs = baseStart + 300_000L,
            )
            val trimNeighbor = ScheduledWindowTrim(
                recordingId = "rec_neighbor",
                startMs = baseStart + 300_000L,
                endMs = baseStart + 3_600_000L,
                prePaddingMinutes = 0,
                postPaddingMinutes = 5,
                trimStart = true,
                trimEnd = false,
            )
            val newRec2 = sampleRecording(
                id = "rec_new_2",
                channelId = "ch-2",
                startMs = baseStart + 600_000L,
                endMs = baseStart + 1_200_000L,
            )

            // Launch Caller 1 (trims neighbor + registers OS tasks) and pause it mid-registration.
            val caller1 = async(Dispatchers.Default) {
                schedulerService.scheduleAutoDvrRecording(
                    item = newRec1,
                    prePaddingMinutes = 0,
                    postPaddingMinutes = 0,
                    trims = listOf(trimNeighbor),
                )
            }
            assertTrue("Caller 1 must reach OS task scheduler", firstCallerInsideOsScheduler.await(5, TimeUnit.SECONDS))

            // Both the new recording AND the trimmed neighbor must be guarded as in-progress while OS tasks register.
            assertTrue("New recording must be marked in-progress", DvrSchedulePlanner.isScheduleInProgress("rec_new_1"))
            assertTrue("Trimmed neighbor must also be marked in-progress (DSK-9)", DvrSchedulePlanner.isScheduleInProgress("rec_neighbor"))

            // Launch Caller 2 concurrently; scheduleMutex must serialize it behind Caller 1.
            val caller2 = async(Dispatchers.Default) {
                schedulerService.scheduleRecording(
                    item = newRec2,
                    prePaddingMinutes = 0,
                    postPaddingMinutes = 0,
                )
            }
            delay(120L)
            assertEquals("Concurrent scheduleInternal must wait on scheduleMutex", 1, activeCalls.get())
            assertFalse("Caller 2 must not enter OS scheduler while Caller 1 holds mutex", "rec_new_2" in scheduledIds)

            releaseFirstCaller.countDown()
            caller1.await()
            caller2.await()

            assertEquals("Concurrent scheduleInternal calls must never overlap", 1, maxConcurrentCalls.get())
            assertEquals(true, inProgressObserved["neighbor_during_rearm"])
            assertEquals(true, inProgressObserved["new1_during_rearm"])
            assertFalse(DvrSchedulePlanner.isScheduleInProgress("rec_new_1"))
            assertFalse(DvrSchedulePlanner.isScheduleInProgress("rec_neighbor"))
            assertFalse(DvrSchedulePlanner.isScheduleInProgress("rec_new_2"))

            assertNotNull(db.recordingDao().find("rec_new_1"))
            assertNotNull(db.recordingDao().find("rec_new_2"))
            assertEquals(baseStart + 300_000L, db.recordingDao().find("rec_neighbor")!!.startMs)

            // Rollback on OS task registration failure must restore trimmed neighbor and release all in-progress guards.
            failNextSchedule.set(true)
            val failingRec = sampleRecording(
                id = "rec_new_fail",
                channelId = "ch-1",
                startMs = baseStart + 300_000L,
                endMs = baseStart + 600_000L,
            )
            val trimAgain = ScheduledWindowTrim(
                recordingId = "rec_neighbor",
                startMs = baseStart + 600_000L,
                endMs = baseStart + 3_600_000L,
                prePaddingMinutes = 0,
                postPaddingMinutes = 5,
                trimStart = true,
                trimEnd = false,
            )
            try {
                schedulerService.scheduleAutoDvrRecording(
                    item = failingRec,
                    prePaddingMinutes = 0,
                    postPaddingMinutes = 0,
                    trims = listOf(trimAgain),
                )
                fail("Expected DvrScheduleUnavailableException on simulated OS scheduler failure")
            } catch (_: DvrScheduleUnavailableException) {
                // Expected
            }
            assertNull("Failed recording must be rolled back", db.recordingDao().find("rec_new_fail"))
            assertEquals(
                "Trimmed neighbor must be rolled back to its prior window on OS scheduler failure",
                baseStart + 300_000L,
                db.recordingDao().find("rec_neighbor")!!.startMs,
            )
            assertFalse(DvrSchedulePlanner.isScheduleInProgress("rec_new_fail"))
            assertFalse(DvrSchedulePlanner.isScheduleInProgress("rec_neighbor"))
        } finally {
            releaseFirstCaller.countDown()
            schedulerService.close()
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-10: recoverDeleting dismisses DELETING row when per-recording folder was already deleted ----

    @Test
    fun desktopRecordingRecoveryDismissesDeletingRowWhenFolderDeletedUnderHealthyRoot() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dsk10-recover-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val dao = db.recordingDao()
        val noSmb = { SmbDvrConfig() }
        try {
            val now = System.currentTimeMillis()

            // 1. Default recordings root is healthy; per-recording folder was deleted before crash (Step 2 -> crash).
            val deletedDefaultDir = paths.dvrRecordingDir("rec_del_default")
            assertFalse(deletedDefaultDir.exists())
            val deletingDefaultRow = sampleRecording(
                id = "rec_del_default",
                channelId = "ch-1",
                startMs = now - 600_000L,
                endMs = now - 10_000L,
                status = Recording.DELETING,
                safDocumentUri = deletedDefaultDir.toURI().toString(),
            )
            dao.upsert(deletingDefaultRow)

            assertEquals(
                DesktopRecordingRecovery.MediaCheck.ABSENT,
                DesktopRecordingRecovery.checkRecoverableMedia(deletingDefaultRow, paths, prefs, noSmb),
            )
            DesktopRecordingRecovery.recoverDeleting(dao, paths, prefs, noSmb)
            val recoveredDefault = dao.find("rec_del_default")!!
            assertEquals(
                "Deleted DELETING row under healthy default root must be DISMISSED, not resurrected as FAILED",
                Recording.DISMISSED,
                recoveredDefault.status,
            )

            // 2. Custom writable root is healthy; per-recording folder was deleted before crash.
            val customRoot = File(tempDir, "custom-dvr-root").apply { mkdirs() }
            val deletedCustomDir = File(customRoot, "rec_del_custom")
            assertFalse(deletedCustomDir.exists())
            prefs.edit(commit = true) { putString(Recording.PREF_DVR_SAF_TREE_URI, customRoot.toURI().toString()) }
            val deletingCustomRow = sampleRecording(
                id = "rec_del_custom",
                channelId = "ch-2",
                startMs = now - 500_000L,
                endMs = now - 10_000L,
                status = Recording.DELETING,
                safDocumentUri = deletedCustomDir.toURI().toString(),
            )
            dao.upsert(deletingCustomRow)

            assertEquals(
                DesktopRecordingRecovery.MediaCheck.ABSENT,
                DesktopRecordingRecovery.checkRecoverableMedia(deletingCustomRow, paths, prefs, noSmb),
            )
            DesktopRecordingRecovery.recoverDeleting(dao, paths, prefs, noSmb)
            assertEquals(Recording.DISMISSED, dao.find("rec_del_custom")!!.status)

            // 3. Contrast: when parent volume root itself is detached/missing, checkRecoverableMedia stays UNKNOWN
            //    so recoverDeleting does not silently dismiss media on an unplugged drive.
            val detachedRoot = File(tempDir, "detached-usb-root")
            assertFalse(detachedRoot.exists())
            val detachedRecDir = File(detachedRoot, "rec_del_detached")
            val deletingDetachedRow = sampleRecording(
                id = "rec_del_detached",
                channelId = "ch-3",
                startMs = now - 400_000L,
                endMs = now - 10_000L,
                status = Recording.DELETING,
                safDocumentUri = detachedRecDir.toURI().toString(),
            )
            dao.upsert(deletingDetachedRow)
            assertEquals(
                DesktopRecordingRecovery.MediaCheck.UNKNOWN,
                DesktopRecordingRecovery.checkRecoverableMedia(deletingDetachedRow, paths, prefs, noSmb),
            )
            DesktopRecordingRecovery.recoverDeleting(dao, paths, prefs, noSmb)
            assertEquals(Recording.FAILED, dao.find("rec_del_detached")!!.status)

            // 4. Contrast: non-DELETING (ACTIVE) row with missing recordedDir under healthy root still returns UNKNOWN.
            val activeMissingDirRow = deletingDefaultRow.copy(
                id = "rec_active_missing_dir",
                channelId = "ch-4",
                status = Recording.ACTIVE,
            )
            assertEquals(
                DesktopRecordingRecovery.MediaCheck.UNKNOWN,
                DesktopRecordingRecovery.checkRecoverableMedia(activeMissingDirRow, paths, prefs, noSmb),
            )
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-22: No double URL-decoding on /stream/file?path= & nasLeadCache key/invalidation ------------

    @Test
    fun companionStreamHandlerAvoidsDoubleDecodingQueryPathAndTracksNasLeadCacheKeysAndInvalidation() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dsk22-stream-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore.withLocalKeyFile(paths.asDesktopPaths())
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val json = Json { ignoreUnknownKeys = true }
        try {
            val recId = "rec_pct_decode"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val tsBytes = ByteArray((Recording.MIN_VALID_TS_BYTES + 1024L).toInt()) { idx ->
                if (idx % 188 == 0) 0x47 else 0x11
            }
            File(recDir, "stream.ts").writeBytes(tsBytes)
            val literalPercentFile = File(recDir, "clip%201.ts").apply {
                writeText("LITERAL_PERCENT20", Charsets.UTF_8)
            }
            val spaceFile = File(recDir, "clip 1.ts").apply {
                writeText("DECODED_SPACE", Charsets.UTF_8)
            }

            // Direct unit checks on resolveContainedMediaFile with alreadyDecoded=true vs false.
            val resolvedAlreadyDecoded = CompanionStreamHandler.resolveContainedMediaFile(
                baseDir = recDir,
                currentDirRel = "",
                rawRelativeUri = "clip%201.ts",
                alreadyDecoded = true,
            )
            assertNotNull(resolvedAlreadyDecoded)
            assertEquals(literalPercentFile.canonicalPath, resolvedAlreadyDecoded!!.first.canonicalPath)

            val resolvedRawEncodedOnce = CompanionStreamHandler.resolveContainedMediaFile(
                baseDir = recDir,
                currentDirRel = "",
                rawRelativeUri = "clip%25201.ts",
                alreadyDecoded = false,
            )
            assertNotNull(resolvedRawEncodedOnce)
            assertEquals(literalPercentFile.canonicalPath, resolvedRawEncodedOnce!!.first.canonicalPath)

            val resolvedRawSpace = CompanionStreamHandler.resolveContainedMediaFile(
                baseDir = recDir,
                currentDirRel = "",
                rawRelativeUri = "clip%201.ts",
                alreadyDecoded = false,
            )
            assertNotNull(resolvedRawSpace)
            assertEquals(spaceFile.canonicalPath, resolvedRawSpace!!.first.canonicalPath)

            // Containment & allowlist must still hold when alreadyDecoded = true.
            assertNull(CompanionStreamHandler.resolveContainedMediaFile(recDir, "", "../outside.ts", alreadyDecoded = true))
            assertNull(CompanionStreamHandler.resolveContainedMediaFile(recDir, "", "secret.txt", alreadyDecoded = true))

            val now = System.currentTimeMillis()
            val pctRec = sampleRecording(
                id = recId,
                channelId = "ch-1",
                startMs = now - 600_000L,
                endMs = now - 10_000L,
                status = Recording.COMPLETE,
                safDocumentUri = recDir.toURI().toString(),
            )
            db.recordingDao().upsert(pctRec)

            val streamHandler = CompanionStreamHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                json = json,
                allowLoopback = true,
                getDatabase = { db },
                canAccessRecording = { _, _, _, _ -> true },
            )

            // End-to-end query route: /stream/file?path=clip%25201.ts -> parseQueryParams decodes ONCE to "clip%201.ts",
            // and routeStreamRequest must NOT decode %20 a second time into "clip 1.ts".
            val queryLiteral = CompanionHttpCodec.parseQueryParams("path=clip%25201.ts&part=0")
            assertEquals("clip%201.ts", queryLiteral["path"])
            val outLiteral = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/file",
                query = queryLiteral,
                headers = emptyMap(),
                output = outLiteral,
            )
            val respLiteral = String(outLiteral.toByteArray(), Charsets.ISO_8859_1)
            assertTrue("Expected 200 OK for literal %20 filename, got: $respLiteral", respLiteral.startsWith("HTTP/1.1 200 OK\r\n"))
            assertEquals("LITERAL_PERCENT20", respLiteral.substringAfter("\r\n\r\n"))

            // Query route for actual space filename: /stream/file?path=clip%201.ts -> serves "clip 1.ts".
            val querySpace = CompanionHttpCodec.parseQueryParams("path=clip%201.ts&part=0")
            assertEquals("clip 1.ts", querySpace["path"])
            val outSpace = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/file",
                query = querySpace,
                headers = emptyMap(),
                output = outSpace,
            )
            val respSpace = String(outSpace.toByteArray(), Charsets.ISO_8859_1)
            assertTrue("Expected 200 OK for space filename, got: $respSpace", respSpace.startsWith("HTTP/1.1 200 OK\r\n"))
            assertEquals("DECODED_SPACE", respSpace.substringAfter("\r\n\r\n"))

            // Path-segment route (not query param) still decodes percent-encoding exactly once.
            val outPathSeg = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/clip%25201.ts",
                query = mapOf("part" to "0"),
                headers = emptyMap(),
                output = outPathSeg,
            )
            val respPathSeg = String(outPathSeg.toByteArray(), Charsets.ISO_8859_1)
            assertTrue(respPathSeg.startsWith("HTTP/1.1 200 OK\r\n"))
            assertEquals("LITERAL_PERCENT20", respPathSeg.substringAfter("\r\n\r\n"))

            // nasLeadCache must key on (recordingId, status, smbRelativePath, smbTargetId, activeTargetId) and invalidate cleanly.
            val cacheField = CompanionStreamHandler::class.java.getDeclaredField("nasLeadCache").apply {
                isAccessible = true
            }
            val nasCache = cacheField.get(streamHandler) as ConcurrentHashMap<*, *>
            assertEquals(0, nasCache.size)

            val smbConfigA = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr_share_a",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            val smbConfigB = smbConfigA.copy(share = "dvr_share_b")
            creds.setSmbDvrConfig(smbConfigA)

            // smbTargetId intentionally differs from smbConfigA/B so matchesSmbConfig returns false with zero network I/O.
            val cacheRec1Dir = paths.dvrRecordingDir("rec_cache_1").apply { mkdirs() }
            File(cacheRec1Dir, "stream.ts").writeBytes(tsBytes)
            val cacheRec1 = sampleRecording(
                id = "rec_cache_1",
                channelId = "ch-2",
                startMs = now - 500_000L,
                endMs = now - 10_000L,
                status = Recording.PARTIAL,
                safDocumentUri = cacheRec1Dir.toURI().toString(),
                smbRelativePath = "dialbird/part0.ts",
                smbTargetId = "other-nas-target",
            )
            db.recordingDao().upsert(cacheRec1)

            streamHandler.routeStreamRequest("HEAD", "/api/dvr/recordings/rec_cache_1/stream", mapOf("part" to "0"), emptyMap(), ByteArrayOutputStream())
            assertEquals("First stream request should populate nasLeadCache", 1, nasCache.size)

            // Changing recording status must produce a distinct cache key instead of serving stale entry.
            db.recordingDao().upsert(cacheRec1.copy(status = Recording.COMPLETE))
            streamHandler.routeStreamRequest("HEAD", "/api/dvr/recordings/rec_cache_1/stream", mapOf("part" to "0"), emptyMap(), ByteArrayOutputStream())
            assertEquals("Status change must distinguish nasLeadCache key", 2, nasCache.size)

            // Changing active SMB NAS target must also produce a distinct cache key.
            creds.setSmbDvrConfig(smbConfigB)
            streamHandler.routeStreamRequest("HEAD", "/api/dvr/recordings/rec_cache_1/stream", mapOf("part" to "0"), emptyMap(), ByteArrayOutputStream())
            assertEquals("Active SMB target change must distinguish nasLeadCache key", 3, nasCache.size)

            // Second recording stays untouched when invalidating only rec_cache_1 via scheduleHandler callback.
            val cacheRec2Dir = paths.dvrRecordingDir("rec_cache_2").apply { mkdirs() }
            File(cacheRec2Dir, "stream.ts").writeBytes(tsBytes)
            val cacheRec2 = cacheRec1.copy(
                id = "rec_cache_2",
                channelId = "ch-3",
                status = Recording.COMPLETE,
                safDocumentUri = cacheRec2Dir.toURI().toString(),
            )
            db.recordingDao().upsert(cacheRec2)
            streamHandler.routeStreamRequest("HEAD", "/api/dvr/recordings/rec_cache_2/stream", mapOf("part" to "0"), emptyMap(), ByteArrayOutputStream())
            assertEquals(4, nasCache.size)

            val scheduleHandler = CompanionScheduleHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths),
                json = json,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { now },
                scheduleLock = Any(),
                getDatabase = { db },
                loadPolicy = { error("Policy not needed in cache invalidation test") },
                canAccessRecording = { _, _, _, _ -> true },
                onRecordingMutated = streamHandler::invalidateNasLeadCache,
            )
            scheduleHandler.invalidateNasLeadCache("rec_cache_1")
            assertEquals("Per-recording invalidation must drop all entries for rec_cache_1 while keeping rec_cache_2", 1, nasCache.size)

            streamHandler.invalidateNasLeadCache(null)
            assertTrue("Global invalidation must clear nasLeadCache", nasCache.isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-33: CompanionHttpCodec rejects duplicate Content-Length (400) & Transfer-Encoding (501) -----

    @Test
    fun companionHttpCodecRejectsDuplicateContentLengthAndTransferEncoding() {
        fun parse(raw: String, authCounter: AtomicInteger): CompanionParseResult =
            CompanionHttpCodec.readHttpRequest(
                input = BufferedInputStream(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))),
                isModuleEnabled = { true },
                checkAuthorized = {
                    authCounter.incrementAndGet()
                    true
                },
            )

        // 1. Mismatched duplicate Content-Length -> 400 Bad Request before auth/body allocation.
        val dupMismatchAuth = AtomicInteger(0)
        val dupMismatch = parse(
            "POST /api/dvr/recordings HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 4\r\nContent-Length: 8\r\n\r\ntest",
            dupMismatchAuth,
        )
        assertTrue("Expected Error for mismatched duplicate Content-Length, got $dupMismatch", dupMismatch is CompanionParseResult.Error)
        assertEquals(400, (dupMismatch as CompanionParseResult.Error).statusCode)
        assertEquals(0, dupMismatchAuth.get())

        // 2. Identical duplicate Content-Length (mixed header case) -> 400 Bad Request.
        val dupSameAuth = AtomicInteger(0)
        val dupSame = parse(
            "POST /api/dvr/recordings HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 4\r\ncontent-length: 4\r\n\r\ntest",
            dupSameAuth,
        )
        assertTrue("Expected Error for duplicate Content-Length, got $dupSame", dupSame is CompanionParseResult.Error)
        assertEquals(400, (dupSame as CompanionParseResult.Error).statusCode)
        assertEquals(0, dupSameAuth.get())

        // 3. Transfer-Encoding: chunked -> 501 Not Implemented before auth/body read.
        val chunkedAuth = AtomicInteger(0)
        val chunked = parse(
            "POST /api/dvr/recordings HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n4\r\ntest\r\n0\r\n\r\n",
            chunkedAuth,
        )
        assertTrue("Expected Error for Transfer-Encoding: chunked, got $chunked", chunked is CompanionParseResult.Error)
        assertEquals(501, (chunked as CompanionParseResult.Error).statusCode)
        assertEquals(0, chunkedAuth.get())

        // 4. Case-insensitive stacked Transfer-Encoding -> 501 Not Implemented.
        val stackedAuth = AtomicInteger(0)
        val stacked = parse(
            "POST /api/dvr/recordings HTTP/1.1\r\nHost: 127.0.0.1\r\ntransfer-encoding: gzip, chunked\r\n\r\n",
            stackedAuth,
        )
        assertTrue("Expected Error for stacked transfer-encoding, got $stacked", stacked is CompanionParseResult.Error)
        assertEquals(501, (stacked as CompanionParseResult.Error).statusCode)
        assertEquals(0, stackedAuth.get())

        // 5. Single valid Content-Length succeeds and runs checkAuthorized once.
        val validAuth = AtomicInteger(0)
        val valid = parse(
            "POST /api/dvr/recordings HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer tok\r\nContent-Length: 4\r\n\r\ntest",
            validAuth,
        )
        assertTrue("Expected Ok for valid single Content-Length, got $valid", valid is CompanionParseResult.Ok)
        val req = (valid as CompanionParseResult.Ok).request
        assertEquals("test", String(req.body, Charsets.UTF_8))
        assertEquals(1, validAuth.get())
    }

    // ---- DSK-23: LinuxSystemdScheduler scoped recovery collision guard & batch rollback ------------------

    @Test
    fun linuxSystemdSchedulerRejectsScopedRecoveryCollisionAndRollsBackFailedBatch() {
        val tempDir = Files.createTempDirectory("dialbird-dsk23-systemd-").toFile()
        try {
            val unitDir = File(tempDir, "units").apply { mkdirs() }
            val fakeAgent = File(tempDir, "dialbird-dvr-agent").apply { writeText("stub") }
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val commands = CopyOnWriteArrayList<List<String>>()
            val failEnable = AtomicBoolean(false)

            val scheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = unitDir,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    if (failEnable.get() && "enable" in cmd && cmd.any { it.contains("rec_new_batch") }) {
                        Result.failure(IllegalStateException("simulated batch enable failure"))
                    } else {
                        Result.success("OK")
                    }
                },
            )

            val scopedRecovery = scheduler.logonRecoveryTaskName()
            val futureMs = System.currentTimeMillis() + 600_000L

            // Scoped recovery unit name must be rejected by scheduleRecordingTask.
            try {
                scheduler.scheduleRecordingTask(
                    recordingId = "rec_collision",
                    startEpochMs = futureMs,
                    taskName = scopedRecovery,
                )
                fail("Expected IllegalArgumentException for scoped recovery unit collision")
            } catch (_: IllegalArgumentException) {
                // Expected
            }

            // Seed one pre-existing unit on disk so we verify rollback restores pre-existing bytes AND deletes new units.
            val existingTask = scheduler.recordingTaskName("rec_existing_batch")
            val newTask = scheduler.recordingTaskName("rec_new_batch")
            val existingService = File(unitDir, "$existingTask.service").apply { writeText("PREV_SERVICE", Charsets.UTF_8) }
            val existingTimer = File(unitDir, "$existingTask.timer").apply { writeText("PREV_TIMER", Charsets.UTF_8) }
            val newService = File(unitDir, "$newTask.service")
            val newTimer = File(unitDir, "$newTask.timer")

            failEnable.set(true)
            val (updated, failed) = scheduler.scheduleRecordingBatch(
                tasks = listOf(
                    DesktopDvrScheduler.ScheduledTaskRequest("rec_existing_batch", futureMs, futureMs + 60_000L, existingTask),
                    DesktopDvrScheduler.ScheduledTaskRequest("rec_new_batch", futureMs, futureMs + 60_000L, newTask),
                    DesktopDvrScheduler.ScheduledTaskRequest("rec_bad_recovery", futureMs, futureMs + 60_000L, scopedRecovery),
                ),
                wakeToRun = true,
                allowLoopback = false,
            )

            assertTrue("Failed batch must report no updated IDs, got $updated", updated.isEmpty())
            assertTrue("rec_existing_batch" in failed)
            assertTrue("rec_new_batch" in failed)
            assertTrue("rec_bad_recovery" in failed)
            assertEquals("Pre-existing service unit must be restored", "PREV_SERVICE", existingService.readText(Charsets.UTF_8))
            assertEquals("Pre-existing timer unit must be restored", "PREV_TIMER", existingTimer.readText(Charsets.UTF_8))
            assertFalse("New service unit must be deleted on batch rollback", newService.exists())
            assertFalse("New timer unit must be deleted on batch rollback", newTimer.exists())
            assertTrue(
                "Newly written timer must be disabled during rollback",
                commands.any { "disable" in it && "$newTask.timer" in it },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---- REG-01: acquireRecordingLock holds a real OS kernel lock across processes -----------------------

    private fun runCrossProcessLockProbe(lockFile: File): Int {
        val javaBin = File(
            File(System.getProperty("java.home"), "bin"),
            if (File.separatorChar == '\\') "java.exe" else "java",
        )
        val child = ProcessBuilder(
            javaBin.absolutePath,
            "-cp",
            System.getProperty("java.class.path"),
            RecordingLockKernelProbeMain::class.java.name,
            lockFile.absolutePath,
        ).redirectErrorStream(true).start()
        try {
            val output = child.inputStream.bufferedReader().use { it.readText() }
            assertTrue("Cross-process lock probe timed out: $output", child.waitFor(20, TimeUnit.SECONDS))
            val exitCode = child.exitValue()
            assertTrue(
                "Unexpected lock probe exit code $exitCode; output=$output",
                exitCode == RecordingLockKernelProbeMain.EXIT_HELD || exitCode == RecordingLockKernelProbeMain.EXIT_ACQUIRED,
            )
            return exitCode
        } finally {
            child.destroyForcibly()
        }
    }

    @Test
    fun reg01_windowsRecordingStorageAcquireRecordingLockHoldsKernelLockAcrossProcesses() {
        val tempDir = Files.createTempDirectory("dialbird-reg01-lock-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val recId = "rec_reg01_kernel_lock"
        var acquiredLock: WindowsRecordingStorage.ActiveRecordingLock? = null
        try {
            val result = WindowsRecordingStorage.acquireRecordingLock(paths, recId)
            assertTrue("Expected Acquired lock result, got $result", result is WindowsRecordingStorage.RecordingLockAcquireResult.Acquired)
            acquiredLock = (result as WindowsRecordingStorage.RecordingLockAcquireResult.Acquired).lock

            val lockFile = WindowsRecordingStorage.lockFileForRecording(paths, recId)
            assertTrue("Expected lock file to exist on disk", lockFile.isFile)

            // A separate JVM process MUST observe the OS kernel lock as held (would fail on Linux/macOS
            // if acquireRecordingLock opened and closed a 2nd FD on the locked inode via Files.readAllBytes).
            assertEquals(
                "Child JVM must observe kernel lock held by parent process (REG-01)",
                RecordingLockKernelProbeMain.EXIT_HELD,
                runCrossProcessLockProbe(lockFile),
            )
            assertFalse(
                "deleteRecordingLockIfIdle must not delete an actively held lock file",
                WindowsRecordingStorage.deleteRecordingLockIfIdle(paths, recId),
            )
            assertTrue("Held lock file must still exist", lockFile.isFile)

            // Releasing the lock must release the OS kernel lock so another process can immediately acquire it.
            acquiredLock.close()
            acquiredLock = null

            assertEquals(
                "Child JVM must acquire lock cleanly after parent releases it",
                RecordingLockKernelProbeMain.EXIT_ACQUIRED,
                runCrossProcessLockProbe(lockFile),
            )
            assertTrue(
                "deleteRecordingLockIfIdle must delete an idle unheld lock file",
                WindowsRecordingStorage.deleteRecordingLockIfIdle(paths, recId),
            )
            assertFalse("Idle lock file should be removed", lockFile.exists())
        } finally {
            runCatching { acquiredLock?.close() }
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-7: --recover finalization latch & daemon shutdown waits for unfinished NonCancellable finalizers

    @Test
    fun dsk7_recoverRegistersFinalizationLatchAndDaemonShutdownAwaitsUnfinishedFinalizers() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dsk7-shutdown-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        ModuleGatingPolicy.persistModules(prefs, EnabledAppModules(iptvLive = true, dvrRecordings = true))
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val releaseFinalizer = CompletableDeferred<Unit>()
        try {
            // 1. --recover CLI runs with a registered finalization latch, recovers orphaned ACTIVE row, and exits cleanly.
            val now = System.currentTimeMillis()
            val seedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                seedDb.recordingDao().upsert(
                    sampleRecording(
                        id = "rec_dsk7_orphan",
                        startMs = now - 600_000L,
                        endMs = now - 60_000L,
                        status = Recording.ACTIVE,
                    ),
                )
            } finally {
                seedDb.close()
            }

            val customLatch = CountDownLatch(1)
            val foreignLatch = CountDownLatch(1)
            WindowsDvrExecutor.registerRecordFinalizationLatch(customLatch)
            WindowsDvrExecutor.clearRecordFinalizationLatch(foreignLatch)
            WindowsDvrExecutor.clearRecordFinalizationLatch(customLatch)

            val recoverExit = DvrAgentRunner.runCli(
                args = arrayOf("--recover", "--data-dir", tempDir.absolutePath, "--no-toasts"),
                registerConfiguredSecrets = false,
            )
            assertEquals("--recover must exit 0 after recovering orphaned recording", 0, recoverExit)
            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val recovered = verifyDb.recordingDao().find("rec_dsk7_orphan")
                assertNotNull(recovered)
                assertNotEquals("Orphaned ACTIVE row must be finalized by --recover", Recording.ACTIVE, recovered!!.status)
            } finally {
                verifyDb.close()
            }

            // 2. Non-shutdown-hook daemon exit with a slow NonCancellable finalizer:
            //    stopActiveCapturesAndDrainJobs reports it unfinished; finishDaemonShutdown writes recovery.pending
            //    and defers DB/lock close + mainCleanedUpLatch until the NonCancellable finalizer actually finishes.
            val finalizerEntered = CompletableDeferred<Unit>()
            val capturingJob = workerScope.launch {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        finalizerEntered.complete(Unit)
                        releaseFinalizer.await()
                    }
                }
            }
            val stopCapturesCalled = AtomicBoolean(false)
            val scopeCancelled = AtomicBoolean(false)
            val unfinished = DvrAgentRunner.stopActiveCapturesAndDrainJobs(
                stopCaptures = { stopCapturesCalled.set(true) },
                recoverJob = null,
                activeJobsProvider = { listOf(capturingJob) },
                cancelScope = {
                    scopeCancelled.set(true)
                    workerScope.cancel()
                },
                graceBeforeCancelMs = 20L,
                graceAfterCancelMs = 40L,
            )
            assertTrue(stopCapturesCalled.get())
            assertTrue(scopeCancelled.get())
            finalizerEntered.await()
            assertEquals("Still-running NonCancellable finalizer must be reported unfinished", listOf(capturingJob), unfinished)

            val pendingRecovery = File(tempDir, "daemon-state/recovery.pending")
            val cleanupClosed = AtomicBoolean(false)
            val mainCleanedUpLatch = CountDownLatch(1)
            DvrAgentRunner.finishDaemonShutdown(unfinished, pendingRecovery) {
                cleanupClosed.set(true)
                mainCleanedUpLatch.countDown()
            }

            assertTrue("recovery.pending must be persisted before waiting on finalizer", pendingRecovery.isFile)
            assertEquals("recover-interrupted", pendingRecovery.readText(Charsets.UTF_8).trim())
            assertFalse("DB/lock close must stay deferred while NonCancellable finalizer runs", cleanupClosed.get())
            assertEquals(1L, mainCleanedUpLatch.count)

            releaseFinalizer.complete(Unit)
            assertTrue(
                "mainCleanedUpLatch must release as soon as unfinished finalizer completes (DSK-7)",
                mainCleanedUpLatch.await(5, TimeUnit.SECONDS),
            )
            assertTrue("DB/lock cleanup callback must have executed once finalizer finished", cleanupClosed.get())
        } finally {
            releaseFinalizer.complete(Unit)
            withContext(NonCancellable) {
                workerScope.coroutineContext[Job]?.cancelAndJoin()
            }
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-20: Same-second equal-length TLS key vault replacement detected cleanly ---------------------

    @Test
    fun dsk20_sameSecondEqualLengthTlsKeyVaultReplacementDetectedByStamperAndRunningServer() {
        val tempDir = Files.createTempDirectory("dialbird-dsk20-vault-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        )
        try {
            // 1. Direct CachedVaultFileStamper proof: exact same-second mtime + exact equal-length + same-inode
            //    in-place replacement inside RECENT_MTIME_HASH_WINDOW_MS triggers SHA-256 recompute & stamp change.
            val syntheticVault = File(tempDir, "synthetic-tls.vault")
            val fixedMs = 1_750_000_000_000L
            val clockMs = AtomicLong(fixedMs + 250L)
            syntheticVault.writeText("VAULT_PAYLOAD_AAA", Charsets.UTF_8)
            Files.setLastModifiedTime(syntheticVault.toPath(), FileTime.fromMillis(fixedMs))

            val stamper = AgentConfiguredSecretsRegistrar.CachedVaultFileStamper(
                file = syntheticVault,
                nowMsProvider = clockMs::get,
            )
            val stamp1 = stamper.currentStamp()
            assertNotNull(stamp1)
            assertEquals(1, stamper.hashComputeCount)

            // Overwrite in-place with identical 17-byte length and restore the exact same whole-second mtime.
            FileOutputStream(syntheticVault, false).use { out ->
                out.write("VAULT_PAYLOAD_BBB".toByteArray(Charsets.UTF_8))
                out.flush()
            }
            Files.setLastModifiedTime(syntheticVault.toPath(), FileTime.fromMillis(fixedMs))
            assertEquals(stamp1!!.length, syntheticVault.length())

            val stamp2 = stamper.currentStamp()
            assertNotNull(stamp2)
            assertEquals("Same-second equal-length edit must re-hash inside 2s window", 2, stamper.hashComputeCount)
            assertNotEquals("SHA-256 stamp must differ after same-second equal-length replacement", stamp1, stamp2)
            assertNotEquals(stamp1.sha256Hex, stamp2!!.sha256Hex)

            // Once mtime ages past RECENT_MTIME_HASH_WINDOW_MS with unchanged metadata, cached stamp is reused.
            clockMs.set(fixedMs + AgentConfiguredSecretsRegistrar.RECENT_MTIME_HASH_WINDOW_MS + 1_000L)
            val stamp3 = stamper.currentStamp()
            assertEquals(stamp2, stamp3)
            assertEquals("Unchanged file outside 2s window must reuse cached stamp without re-hashing", 2, stamper.hashComputeCount)

            // 2. End-to-end LanDvrCompanionServer.isIdentityCurrent() proof: replacing tlsKeysFile in-place
            //    with a newly rotated companion identity while preserving the exact same inode (fileKey) and
            //    lastModifiedTime still reports stale.
            runBlocking { seedCompanionOwner(paths) }
            server.start()

            val desktopPaths = paths.asDesktopPaths()
            val tlsKeysFile = desktopPaths.tlsKeysFile
            assertTrue(tlsKeysFile.isFile)
            val origBytes = tlsKeysFile.readBytes()

            // Generate a fresh companion identity encrypted with the same vault key, then restore origBytes
            // in-place so the server caches the exact inode & mtime of tlsKeysFile before same-second replacement.
            val appStore = WindowsTlsKeyStore(desktopPaths)
            appStore.delete(PairingTls.COMPANION_ALIAS)
            appStore.registerGlobally()
            forgetCachedCompanionServerIdentity()
            PairingTls.loadOrCreateCompanionServerIdentity()
            val rotatedBytes = tlsKeysFile.readBytes()

            FileOutputStream(tlsKeysFile, false).use { out ->
                out.write(origBytes)
                out.flush()
            }
            val origModifiedTime = Files.getLastModifiedTime(tlsKeysFile.toPath())
            assertTrue("Server serving original identity must report current", server.isIdentityCurrent())

            // Overwrite the exact same file in-place (preserving fileKey/inode) and restore exact original mtime.
            FileOutputStream(tlsKeysFile, false).use { out ->
                out.write(rotatedBytes)
                out.flush()
            }
            Files.setLastModifiedTime(tlsKeysFile.toPath(), origModifiedTime)

            assertFalse(
                "Running companion server must detect same-second TLS key vault replacement (DSK-20)",
                server.isIdentityCurrent(),
            )
        } finally {
            server.close()
            forgetCachedCompanionServerIdentity()
            tempDir.deleteRecursively()
        }
    }
}

object RecordingLockKernelProbeMain {
    const val EXIT_ACQUIRED = 10
    const val EXIT_HELD = 20

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) exitProcess(2)
        val path = Path.of(args[0])
        try {
            FileChannel.open(path, StandardOpenOption.WRITE).use { ch ->
                val lock = try {
                    ch.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null) {
                    runCatching { lock.release() }
                    exitProcess(EXIT_ACQUIRED)
                } else {
                    exitProcess(EXIT_HELD)
                }
            }
        } catch (_: IOException) {
            // On Windows, opening/locking a region exclusively locked by another process can throw IOException.
            exitProcess(EXIT_HELD)
        }
    }
}
