package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.sun.jna.Platform
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class WindowsRecordingSchedulerIntegrationTest {

    @Test
    fun realTaskSchedulerCapturesLoopbackMpegTsIntoRoomWalAndServesLanCompanion() = runBlocking {
        assumeTrue("Integration test runs on Windows Task Scheduler", Platform.isWindows())

        val tempDir = Files.createTempDirectory("dialbird-dvr-integ-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        ModuleGatingPolicy.persistModules(
            WindowsPreferencesStore(paths),
            EnabledAppModules(iptvLive = true, dvrRecordings = true),
        )
        val scheduler = WindowsTaskScheduler(paths)
        val recId = "rec_test_${System.currentTimeMillis()}"
        val testTaskName = scheduler.recordingTaskName(recId, prefix = "DVR_Test_")

        val runningServer = AtomicBoolean(true)
        var httpServer: ServerSocket? = null
        var serverPool: java.util.concurrent.ExecutorService? = null
        var companionServer: LanDvrCompanionServer? = null
        var db: DialbirdDatabase? = null
        var testFailure: Throwable? = null
        try {
            // Local synthetic HTTP server emitting valid 188-byte MPEG-TS sync packets (0x47).
            val tsPacket = ByteArray(188).apply {
                this[0] = 0x47
                this[1] = 0x40
                this[2] = 0x11
                this[3] = 0x10
                for (i in 4 until 188) this[i] = (i and 0xFF).toByte()
            }
            val boundServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).also { httpServer = it }
            val serverPort = boundServer.localPort
            val pool = Executors.newCachedThreadPool().also { serverPool = it }
            pool.execute {
                while (runningServer.get() && !boundServer.isClosed) {
                    val sock = try {
                        boundServer.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute {
                        sock.use { client ->
                            val out = client.getOutputStream()
                            val hdr = (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: video/mp2t\r\n" +
                                    "Cache-Control: no-cache\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(Charsets.ISO_8859_1)
                            out.write(hdr)
                            out.flush()
                            val chunk = ByteArray(188 * 20)
                            for (k in 0 until 20) {
                                System.arraycopy(tsPacket, 0, chunk, k * 188, 188)
                            }
                            runCatching {
                                while (runningServer.get()) {
                                    out.write(chunk)
                                    out.flush()
                                    Thread.sleep(60L)
                                }
                            }
                        }
                    }
                }
            }
            val openedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile).also { db = it }
            // Seed Room KMP WAL database + DPAPI credential store while desktop UI is closed.
            DesktopCredentialStore(paths.secretsFile).setSecrets("src-loop", com.dialbird.app.data.config.SourceSecrets())
            openedDb.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-loop",
                    name = "Loopback Synthetic",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            openedDb.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-loop",
                        sourceId = "src-loop",
                        streamRef = "http://127.0.0.1:$serverPort/live.ts",
                        title = "Loopback TS HD",
                        canonicalKey = "loop",
                        visibility = "visible",
                    ),
                ),
            )

            val now = System.currentTimeMillis()
            val rec = Recording(
                id = recId,
                channelId = "ch-loop",
                sourceId = "src-loop",
                channelTitle = "Loopback TS HD",
                groupKey = "test",
                feedKey = "loop",
                title = "Automated DVR Verification",
                startMs = now + 500L,
                endMs = now + 20_000L,
                status = Recording.SCHEDULED,
                detail = "Scheduled by test",
                detailCode = RecordingDetailCodes.SCHEDULED,
            )
            openedDb.recordingDao().upsert(rec)
            // Close writer handle before spawning detached agent process (test re-opens below cleanly).
            openedDb.close()
            db = null

            // Register and run real per-user Windows Task Scheduler job (`\Dialbird\DVR_Test_<id>`).
            val schedRes = scheduler.scheduleRecordingTask(
                recordingId = recId,
                startEpochMs = now + 120_000L, // Trigger explicitly below via schtasks /Run for deterministic speed
                taskName = testTaskName,
                wakeToRun = false,
                allowLoopback = true,
            )
            assertTrue("schtasks /Create failed: ${schedRes.exceptionOrNull()}", schedRes.isSuccess)
            assertTrue("Task must exist in Windows Task Scheduler", scheduler.queryTaskExists(testTaskName))

            val runRes = scheduler.runTaskNow(testTaskName)
            assertTrue("schtasks /Run failed: ${runRes.exceptionOrNull()}", runRes.isSuccess)

            // Poll Room KMP WAL database from an independent handle until agent completes capture.
            var completedRec: Recording? = null
            val deadlineMs = System.currentTimeMillis() + 35_000L
            while (System.currentTimeMillis() < deadlineMs) {
                delay(500L)
                val probeDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                val found = try {
                    probeDb.recordingDao().find(recId)
                } finally {
                    probeDb.close()
                }
                if (found != null && found.status == Recording.COMPLETE) {
                    completedRec = found
                    break
                }
                if (found != null && found.status == Recording.FAILED) {
                    throw AssertionError("Agent marked recording FAILED: ${found.detailCode} / ${found.detail}")
                }
            }

            assertNotNull("Timed out waiting for Windows Task Scheduler agent to complete recording", completedRec)
            val savedRec = completedRec!!
            assertEquals(Recording.COMPLETE, savedRec.status)
            assertEquals(RecordingDetailCodes.COMPLETED, savedRec.detailCode)

            val prefs = WindowsPreferencesStore(paths)
            val files = WindowsRecordingStorage.resolveLocalPlayableFiles(savedRec, paths, prefs)
            assertTrue("Expected non-empty playable .ts output files, got $files", files.isNotEmpty())
            val firstTs = files.first()
            assertTrue("Expected TS bytes >= 188, got ${firstTs.length()}", firstTs.length() >= 188L)
            assertEquals(0x47, firstTs.readBytes()[0].toInt() and 0xFF)

            // Verify LanDvrCompanionServer TLS pair / status / list / schedule / cancel / delete / stream endpoints!
            companionServer = LanDvrCompanionServer(
                paths = paths,
                scheduler = scheduler,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
            )
            seedCompanionOwner(paths)
            val companionPort = companionServer.start()
            val expectedFp = companionServer.fingerprint
            val pairSecret = companionServer.pairingSecret()

            val trustPinned = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val cert = chain?.firstOrNull() ?: throw SecurityException("Missing server cert")
                    val actualFp = com.dialbird.app.data.config.PairingTls.certificateFingerprint(cert)
                    if (!actualFp.equals(expectedFp, ignoreCase = true)) {
                        throw SecurityException("Fingerprint mismatch: $actualFp != $expectedFp")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustPinned), null) }
            val tlsClient = OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, trustPinned)
                .hostnameVerifier(HostnameVerifier { _, _ -> true })
                .build()

            val base = "https://127.0.0.1:$companionPort"
            // Unauthenticated status must return 401
            tlsClient.newCall(Request.Builder().url("$base/api/dvr/status").build()).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // Pair
            val pairJson = """{"label":"Phase2TestPhone","pairSecret":"$pairSecret"}"""
            val pairRespBody = tlsClient.newCall(
                Request.Builder()
                    .url("$base/api/dvr/pair")
                    .post(pairJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string()
            }
            val bearer = Json.parseToJsonElement(pairRespBody).jsonObject["bearerToken"]!!.jsonPrimitive.content

            // Authenticated status + recordings list + byte-range stream of captured TS
            tlsClient.newCall(
                Request.Builder().url("$base/api/dvr/status").header("Authorization", "Bearer $bearer").build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("\"ok\":true"))
            }
            tlsClient.newCall(
                Request.Builder().url("$base/api/dvr/recordings").header("Authorization", "Bearer $bearer").build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val arr = Json.parseToJsonElement(resp.body!!.string()).jsonArray
                assertTrue(arr.any { it.jsonObject["id"]?.jsonPrimitive?.content == recId })
            }
            tlsClient.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream")
                    .header("Authorization", "Bearer $bearer")
                    .header("Range", "bytes=0-187")
                    .build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                val chunk = resp.body!!.bytes()
                assertEquals(188, chunk.size)
                assertEquals(0x47, chunk[0].toInt() and 0xFF)
            }

            // Schedule -> Cancel -> Delete over TLS
            val extraId = "companion-sched-1"
            val schedBody = """{"id":"$extraId","channelId":"ch-loop","sourceId":"src-loop","title":"Remote Companion Show","startMs":${now + 60_000L},"endMs":${now + 120_000L}}"""
            tlsClient.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(schedBody.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(201, resp.code)
            }
            tlsClient.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$extraId/cancel")
                    .header("Authorization", "Bearer $bearer")
                    .post(ByteArray(0).toRequestBody(null))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            tlsClient.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$extraId")
                    .header("Authorization", "Bearer $bearer")
                    .delete()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            val verifyDeletedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                // H13: Deleting a future cancelled (FAILED + STOPPED_BY_USER) row writes a Dismissed tombstone
                // so Auto-DVR cannot re-schedule it while hiding it from normal listings and Companion API.
                assertEquals(Recording.DISMISSED, verifyDeletedDb.recordingDao().find(extraId)?.status)
                assertTrue(verifyDeletedDb.recordingDao().getAll().none { it.id == extraId })
            } finally {
                verifyDeletedDb.close()
            }
            tlsClient.newCall(
                Request.Builder().url("$base/api/dvr/recordings").header("Authorization", "Bearer $bearer").build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val arr = Json.parseToJsonElement(resp.body!!.string()).jsonArray
                assertFalse(arr.any { it.jsonObject["id"]?.jsonPrimitive?.content == extraId })
            }
        } catch (t: Throwable) {
            testFailure = t
            throw t
        } finally {
            runCatching { companionServer?.close() }
            runCatching { runningServer.set(false) }
            runCatching { httpServer?.close() }
            runCatching { serverPool?.shutdownNow() }
            runCatching { db?.close() }
            val deletedOk = runCatching {
                scheduler.deleteTask(testTaskName)
                !scheduler.queryTaskExists(testTaskName)
            }.getOrDefault(false)
            tempDir.deleteRecursively()
            if (testFailure == null) {
                assertTrue("Test Task Scheduler job must be deleted cleanly", deletedOk)
            }
        }
    }
}
