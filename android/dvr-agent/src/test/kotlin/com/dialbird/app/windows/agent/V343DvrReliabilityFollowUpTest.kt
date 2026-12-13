package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Follow-up review of the desktop DVR remediation: capture watcher resilience (item 6) and localized details (D-45). */
class V343DvrReliabilityFollowUpTest {

    private fun rec(
        id: String,
        status: String,
        startMs: Long,
        endMs: Long,
        channelId: String = "ch-1",
        sourceId: String = "src-1",
        detailCode: String? = null,
    ) = Recording(
        id = id,
        channelId = channelId,
        sourceId = sourceId,
        channelTitle = "News",
        groupKey = "News",
        feedKey = "news",
        title = "Evening News",
        startMs = startMs,
        endMs = endMs,
        status = status,
        detailCode = detailCode,
    )

    // ---- Item 6: transient DB read errors never stop an active capture -----------------------------------------

    @Test
    fun watcherRetriesTransientReadErrorsWithBackoffAndOnlyStopsWhenTheRowIsConfirmedGone() = runBlocking {
        val now = 1_000_000L
        val active = rec("rec_w", Recording.ACTIVE, now - 60_000L, now + 3_600_000L)
        val reads = ArrayDeque<() -> Recording?>(
            listOf(
                { throw SQLException("database is locked (SQLITE_BUSY)") },
                { throw SQLException("database is locked (SQLITE_BUSY)") },
                { throw SQLException("database is locked (SQLITE_BUSY)") },
                { active },
                { active },
                { null },
            ),
        )
        val sleeps = ArrayList<Long>()
        var stops = 0
        var readsAtStop = -1
        WindowsDvrExecutor.monitorRecordingRow(
            initialEndMs = active.endMs,
            readRow = { reads.removeFirst().invoke() },
            stopCapture = {
                stops++
                readsAtStop = 6 - reads.size
            },
            nowMs = { now },
            sleep = { sleeps += it },
        )
        assertEquals("the capture is stopped exactly once", 1, stops)
        assertEquals("only the confirmed-missing row (6th read) stops it, never a failed read", 6, readsAtStop)
        assertEquals(listOf(1_200L, 2_400L, 4_800L, 9_600L, 1_200L, 1_200L), sleeps)
    }

    @Test
    fun watcherStopsOnStopRequestsStatusChangesAndTheKnownWindowEnd() = runBlocking {
        val now = AtomicLong(1_000_000L)
        val active = rec("rec_s", Recording.ACTIVE, now.get() - 60_000L, now.get() + 3_600_000L)

        suspend fun stopsAfter(vararg rows: () -> Recording?): Int {
            val queue = ArrayDeque(rows.toList())
            var stoppedAt = -1
            WindowsDvrExecutor.monitorRecordingRow(
                initialEndMs = active.endMs,
                readRow = { queue.removeFirst().invoke() },
                stopCapture = { stoppedAt = rows.size - queue.size },
                nowMs = { now.get() },
                sleep = {},
            )
            return stoppedAt
        }

        assertEquals(2, stopsAfter({ active }, { active.copy(detailCode = RecordingDetailCodes.STOPPED_BY_USER) }))
        assertEquals(1, stopsAfter({ active.copy(status = Recording.DELETING) }))
        assertEquals(1, stopsAfter({ active.copy(status = Recording.PARTIAL) }))
        // A rescheduled (shortened) window seen in the row is honoured even while later reads fail.
        val shortened = active.copy(endMs = now.get() + 5_000L)
        assertEquals(
            3,
            stopsAfter(
                { shortened },
                { throw SQLException("database is locked") },
                {
                    now.addAndGet(10_000L)
                    throw SQLException("database is locked")
                },
            ),
        )
    }

    @Test
    fun watchBackoffIsCapped() {
        assertEquals(WindowsDvrExecutor.WATCH_INTERVAL_MS, WindowsDvrExecutor.watchDelayMs(0))
        assertEquals(2_400L, WindowsDvrExecutor.watchDelayMs(1))
        assertEquals(WindowsDvrExecutor.WATCH_MAX_BACKOFF_MS, WindowsDvrExecutor.watchDelayMs(4))
        assertEquals(WindowsDvrExecutor.WATCH_MAX_BACKOFF_MS, WindowsDvrExecutor.watchDelayMs(60))
    }

    // ---- D-45 remainder: executor validation errors are stored as codes, not English text -----------------------

    @Test
    fun executorValidationErrorsStoreABlankDetailSoTheUiLocalizesTheCode() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d45-executor-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Disabled",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    enabled = false,
                ),
            )
            db.channelDao().insertBatch(listOf(ChannelEntity("ch-1", "src-1", "http://192.168.1.50/live.ts", title = "News")))
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(rec("rec_disabled", Recording.SCHEDULED, now - 1_000L, now + 60_000L))

            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val result = WindowsDvrExecutor(paths)
                .executeRecording("rec_disabled", showToast = false, scheduler = scheduler, dbOverride = db)

            val saved = db.recordingDao().find("rec_disabled")!!
            assertEquals(Recording.FAILED, saved.status)
            assertEquals(RecordingDetailCodes.SOURCE_DISABLED, saved.detailCode)
            assertEquals("the UI shows the localized SOURCE_DISABLED text", "", saved.detail)
            assertFalse(result.success)
            assertTrue("the agent log still names the reason: ${result.detail}", result.detail.isNotBlank())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    /** Loopback source answering every connection with [respond]; LiveCapture reconnects after each one. */
    private suspend fun <T> withScriptedSource(respond: (java.io.OutputStream) -> Unit, block: suspend (port: Int) -> T): T {
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val acceptThread = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread { sock.use { client -> runCatching { respond(client.getOutputStream()) } } }
                    .apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        try {
            return block(server.localPort)
        } finally {
            runCatching { server.close() }
            acceptThread.join(1_000L)
        }
    }

    private suspend fun captureAgainst(
        prefix: String,
        respond: (java.io.OutputStream) -> Unit,
        windowMs: Long,
    ): Pair<Recording, WindowsDvrExecutor.ExecutionResult> {
        val tempDir = Files.createTempDirectory(prefix).toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            return withScriptedSource(respond) { port ->
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "Loopback",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(listOf(ChannelEntity("ch-1", "src-1", "http://127.0.0.1:$port/live.ts", title = "News")))
                val now = System.currentTimeMillis()
                db.recordingDao().upsert(rec("rec_cap", Recording.SCHEDULED, now - 1_000L, now + windowMs))
                val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
                val result = WindowsDvrExecutor(paths, allowLoopbackStreams = true)
                    .executeRecording("rec_cap", showToast = false, scheduler = scheduler, dbOverride = db)
                db.recordingDao().find("rec_cap")!! to result
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun providerCaptureFailuresStoreDetailCodesInsteadOfEnglishDiagnostics() = runBlocking {
        val (saved, result) = captureAgainst(
            prefix = "dialbird-d45-http403-",
            respond = { out ->
                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            },
            windowMs = 4_000L,
        )
        assertEquals(Recording.FAILED, saved.status)
        assertEquals(RecordingDetailCodes.STREAM_ERROR, saved.detailCode)
        assertEquals("the UI localizes STREAM_ERROR instead of 'Provider returned HTTP 403.'", "", saved.detail)
        assertFalse(result.success)
        assertTrue("the agent log keeps the provider diagnostic: ${result.detail}", result.detail.isNotBlank())
    }

    @Test
    fun partialCaptureNotesStoreThePartialCodeInsteadOfEnglishText() = runBlocking {
        val packet = ByteArray(188) { i -> if (i == 0) 0x47 else (i and 0x7F).toByte() }
        val (saved, result) = captureAgainst(
            prefix = "dialbird-d45-partial-",
            respond = { out ->
                // Every connection delivers a little media and then drops: "part of the live stream was unavailable".
                out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                repeat(40) { out.write(packet) }
                out.flush()
            },
            windowMs = 3_000L,
        )
        assertEquals(result.detail, Recording.PARTIAL, saved.status)
        assertEquals(RecordingDetailCodes.PARTIAL, saved.detailCode)
        assertEquals("the UI localizes PARTIAL instead of 'Part of the live stream was unavailable.'", "", saved.detail)
        assertTrue(result.success)
    }

    // ---- Item 6: a clean cancel while the stream is being resolved ---------------------------------------------

    private suspend fun cancelWhileResolving(db: DialbirdDatabase, paths: WindowsPlatformPaths, id: String) {
        val entered = CompletableDeferred<Unit>()
        val executor = WindowsDvrExecutor(paths)
        executor.beforeResolveRequestForTest = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
        coroutineScope {
            val job = launch(Dispatchers.IO) {
                executor.executeRecording(id, showToast = false, scheduler = scheduler, dbOverride = db)
            }
            withTimeout(15_000L) { entered.await() }
            assertEquals("the row was claimed before resolving", Recording.ACTIVE, db.recordingDao().find(id)!!.status)
            job.cancelAndJoin()
        }
    }

    @Test
    fun cancellingAResumedRecordingWhileItsStreamResolvesKeepsThePriorPart() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-item6-cancel-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val prefs = WindowsPreferencesStore(paths)
            val dao = db.recordingDao()
            val now = System.currentTimeMillis()
            // Re-queued by recovery after a crash, with the first run's media on disk.
            dao.upsert(
                rec("rec_resumed", Recording.SCHEDULED, now - 60_000L, now + 600_000L, detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED),
            )
            File(WindowsRecordingStorage.resolveRecordingDir(dao.find("rec_resumed")!!, paths, prefs).apply { mkdirs() }, "stream.ts")
                .writeBytes(ByteArray(188 * 10) { 0x47 })
            dao.upsert(rec("rec_fresh", Recording.SCHEDULED, now - 60_000L, now + 600_000L, channelId = "ch-2"))

            cancelWhileResolving(db, paths, "rec_resumed")
            dao.find("rec_resumed")!!.let {
                assertEquals("the media captured before the interruption is kept", Recording.PARTIAL, it.status)
                assertEquals(RecordingDetailCodes.INTERRUPTED_RESUMED, it.detailCode)
                assertEquals("", it.detail)
            }

            cancelWhileResolving(db, paths, "rec_fresh")
            dao.find("rec_fresh")!!.let {
                assertEquals(Recording.FAILED, it.status)
                assertEquals(RecordingDetailCodes.STOPPED_BY_USER, it.detailCode)
                assertEquals("", it.detail)
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    // ---- D-45 remainder: LAN Companion writes no English detail text ------------------------------------------

    private fun createPinnedClient(expectedFp: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw SecurityException("Missing cert")
                if (!PairingTls.certificateFingerprint(cert).equals(expectedFp, ignoreCase = true)) {
                    throw SecurityException("Fingerprint mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .build()
    }

    @Test
    fun companionScheduleAndCancelStoreDetailCodesWithBlankDetail() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d45-companion-").toFile()
        val clockMs = AtomicLong(10_000_000L)
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            WindowsPreferencesStore(paths).edit { putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true) }
            val seed = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                seed.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-g",
                        name = "M3U",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                seed.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-off",
                        name = "Off",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = false,
                    ),
                )
                seed.channelDao().insertBatch(
                    listOf(
                        ChannelEntity("ch-g", "src-g", "http://192.168.1.50/live/g.ts", canonicalKey = "g_hd", title = "G HD"),
                        ChannelEntity("ch-off", "src-off", "http://192.168.1.50/live/off.ts", canonicalKey = "off_hd", title = "Off HD"),
                    ),
                )
                // An ACTIVE row whose capture is gone (no lock held): cancel finalizes it directly.
                seed.recordingDao().upsert(
                    rec("rec_orphan", Recording.ACTIVE, clockMs.get() - 5_000L, clockMs.get() + 60_000L, "ch-g", "src-g"),
                )
                // Orphaned ACTIVE rows deleted during "capture": one whose NAS part cannot be removed (SMB is not
                // configured, so the delete is refused after the stop) and one that is removed outright.
                seed.recordingDao().upsert(
                    rec("rec_del_nas", Recording.ACTIVE, clockMs.get() - 5_000L, clockMs.get() + 60_000L, "ch-g", "src-g")
                        .copy(startMs = clockMs.get() - 3_000L, smbRelativePath = "Dialbird\\Evening News.ts"),
                )
                seed.recordingDao().upsert(
                    rec("rec_del", Recording.ACTIVE, clockMs.get() - 5_000L, clockMs.get() + 60_000L, "ch-g", "src-g")
                        .copy(startMs = clockMs.get() - 4_000L),
                )
            } finally {
                seed.close()
            }
            seedCompanionOwner(paths)

            val server = LanDvrCompanionServer(
                paths = paths,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
            )
            try {
                val port = server.start()
                val client = createPinnedClient(server.fingerprint)
                val base = "https://127.0.0.1:$port"
                val bearer = client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/pair")
                        .post("""{"label":"Test","pairSecret":"${server.pairingSecret()}"}""".toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
                }
                fun post(path: String, body: String) = client.newCall(
                    Request.Builder()
                        .url("$base$path")
                        .header("Authorization", "Bearer $bearer")
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { it.code }
                fun postForBody(path: String, body: String) = client.newCall(
                    Request.Builder()
                        .url("$base$path")
                        .header("Authorization", "Bearer $bearer")
                        .post(body.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { it.code to it.body!!.string() }
                fun delete(path: String) = client.newCall(
                    Request.Builder().url("$base$path").header("Authorization", "Bearer $bearer").delete().build(),
                ).execute().use { it.code }
                fun list() = client.newCall(
                    Request.Builder().url("$base/api/dvr/recordings").header("Authorization", "Bearer $bearer").get().build(),
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    Json.parseToJsonElement(resp.body!!.string()).jsonArray.associateBy { it.jsonObject["id"]!!.jsonPrimitive.content }
                }

                val schedule = """
                    {"id":"rec_lan_1","channelId":"ch-g","sourceId":"src-g","title":"Show",
                     "startMs":${clockMs.get() + 600_000L},"endMs":${clockMs.get() + 1_200_000L}}
                """.trimIndent()
                assertEquals(201, post("/api/dvr/recordings/schedule", schedule))
                assertEquals(200, post("/api/dvr/recordings/rec_lan_1/cancel", ""))
                assertEquals(200, post("/api/dvr/recordings/rec_orphan/cancel", ""))

                val check = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                try {
                    val cancelled = check.recordingDao().find("rec_lan_1")!!
                    assertEquals(Recording.FAILED, cancelled.status)
                    assertEquals(RecordingDetailCodes.STOPPED_BY_USER, cancelled.detailCode)
                    assertEquals("UI localizes STOPPED_BY_USER instead of 'Cancelled by LAN Companion'", "", cancelled.detail)
                    val stopped = check.recordingDao().find("rec_orphan")!!
                    assertEquals(Recording.FAILED, stopped.status)
                    assertEquals(RecordingDetailCodes.STOPPED_BY_USER, stopped.detailCode)
                    assertEquals("UI localizes STOPPED_BY_USER instead of 'Stopped by LAN Companion'", "", stopped.detail)
                } finally {
                    check.close()
                }

                // Delete during capture: the "Stopping for delete" / "Deleted via LAN Companion" transitions are codes too.
                assertEquals("SMB is not configured, so the NAS part cannot be deleted", 409, delete("/api/dvr/recordings/rec_del_nas"))
                assertEquals(200, delete("/api/dvr/recordings/rec_del"))
                val check3 = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                try {
                    val kept = check3.recordingDao().find("rec_del_nas")!!
                    assertEquals("the stopped capture is finalized before the refused delete", Recording.PARTIAL, kept.status)
                    assertEquals(RecordingDetailCodes.STOPPED_BY_USER, kept.detailCode)
                    assertEquals("UI localizes STOPPED_BY_USER instead of 'Deleted via LAN Companion'", "", kept.detail)
                    assertEquals(null, check3.recordingDao().find("rec_del"))
                } finally {
                    check3.close()
                }

                // Apple clients get the code to localize, since the stored detail is blank.
                val listed = list()
                assertEquals(
                    RecordingDetailCodes.STOPPED_BY_USER,
                    listed.getValue("rec_lan_1").jsonObject["detailCode"]!!.jsonPrimitive.content,
                )
                assertEquals("", listed.getValue("rec_lan_1").jsonObject["detail"]!!.jsonPrimitive.content)

                // Scheduling errors carry a machine-readable code next to the English text (older clients).
                val (refusedCode, refusedBody) = postForBody(
                    "/api/dvr/recordings/schedule",
                    """
                        {"id":"rec_lan_off","channelId":"ch-off","sourceId":"src-off","title":"Off Show",
                         "startMs":${clockMs.get() + 600_000L},"endMs":${clockMs.get() + 1_200_000L}}
                    """.trimIndent(),
                )
                assertEquals(409, refusedCode)
                val refused = Json.parseToJsonElement(refusedBody).jsonObject
                assertEquals("SOURCE_DISABLED", refused["code"]!!.jsonPrimitive.content)
                assertTrue(refused["error"]!!.jsonPrimitive.content.isNotBlank())

                // A fresh schedule is stored with the SCHEDULED code and no English "Scheduled via LAN Companion".
                val schedule2 = """
                    {"id":"rec_lan_2","channelId":"ch-g","sourceId":"src-g","title":"Later Show",
                     "startMs":${clockMs.get() + 2_400_000L},"endMs":${clockMs.get() + 3_000_000L}}
                """.trimIndent()
                assertEquals(201, post("/api/dvr/recordings/schedule", schedule2))
                val check2 = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                try {
                    val scheduled = check2.recordingDao().find("rec_lan_2")!!
                    assertEquals(Recording.SCHEDULED, scheduled.status)
                    assertEquals(RecordingDetailCodes.SCHEDULED, scheduled.detailCode)
                    assertEquals("", scheduled.detail)
                } finally {
                    check2.close()
                }
            } finally {
                server.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
