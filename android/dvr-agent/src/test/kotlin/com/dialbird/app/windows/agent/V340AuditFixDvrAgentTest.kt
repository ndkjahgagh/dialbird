package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class V340AuditFixDvrAgentTest {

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

    private fun pairBearerToken(client: OkHttpClient, base: String, secret: String): String =
        client.newCall(
            Request.Builder()
                .url("$base/api/dvr/pair")
                .post("""{"label":"AuditFixTest","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
        }

    private fun tsChunk(): ByteArray {
        val tsPacket = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x40
            this[2] = 0x11
            this[3] = 0x10
            for (i in 4 until 188) this[i] = (i and 0xFF).toByte()
        }
        val chunk = ByteArray(188 * 25)
        for (k in 0 until 25) {
            System.arraycopy(tsPacket, 0, chunk, k * 188, 188)
        }
        return chunk
    }

    @Test
    fun d26DvrExecutorReachesThirdXtreamHostAndExtrasOnlyHostAndTerminatesOnExhaustion() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d26-dvr-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val desktopPaths = DesktopPlatformPaths.detect(tempDir)
        val creds = DesktopCredentialStore(desktopPaths)

        val primaryHits = AtomicInteger(0)
        val backupHits = AtomicInteger(0)
        val extraHits = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val deadPrimaryServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val deadBackupServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val goodExtraServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val chunk = tsChunk()

        fun start404Server(server: ServerSocket, counter: AtomicInteger): Thread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    counter.incrementAndGet()
                    sock.use { client ->
                        runCatching {
                            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            client.getOutputStream().write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            client.getOutputStream().flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val t1 = start404Server(deadPrimaryServer, primaryHits)
        val t2 = start404Server(deadBackupServer, backupHits)
        val t3 = Thread {
            while (running.get() && !goodExtraServer.isClosed) {
                val sock = runCatching { goodExtraServer.accept() }.getOrNull() ?: break
                Thread {
                    extraHits.incrementAndGet()
                    sock.use { client ->
                        runCatching {
                            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = client.getOutputStream()
                            out.write(
                                "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.flush()
                            while (running.get()) {
                                out.write(chunk)
                                out.flush()
                                Thread.sleep(60L)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            // Case 1: Dead primary + dead backup + working 3rd host in xtreamFallbackBaseUrls
            val secrets1 = SourceSecrets(
                xtreamBaseUrl = "http://127.0.0.1:${deadPrimaryServer.localPort}",
                xtreamBackupBaseUrl = "http://127.0.0.1:${deadBackupServer.localPort}",
                xtreamFallbackBaseUrls = listOf("http://127.0.0.1:${goodExtraServer.localPort}"),
                xtreamUsername = "u1",
                xtreamPassword = "p1",
                streamStorageKey = StreamFieldCipher.newKey(),
            )
            creds.setSecrets("src-xt1", secrets1)
            // Case 2: Blank xtreamBackupBaseUrl with extras-only host
            val secrets2 = SourceSecrets(
                xtreamBaseUrl = "http://127.0.0.1:${deadPrimaryServer.localPort}",
                xtreamBackupBaseUrl = "",
                xtreamFallbackBaseUrls = listOf("http://127.0.0.1:${goodExtraServer.localPort}"),
                xtreamUsername = "u2",
                xtreamPassword = "p2",
                streamStorageKey = StreamFieldCipher.newKey(),
            )
            creds.setSecrets("src-xt2", secrets2)
            // Case 3: Dead primary + dead backup with NO third host (must fail once, never loop on backup)
            val secrets3 = SourceSecrets(
                xtreamBaseUrl = "http://127.0.0.1:${deadPrimaryServer.localPort}",
                xtreamBackupBaseUrl = "http://127.0.0.1:${deadBackupServer.localPort}",
                xtreamUsername = "u3",
                xtreamPassword = "p3",
                streamStorageKey = StreamFieldCipher.newKey(),
            )
            creds.setSecrets("src-xt3", secrets3)

            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-xt1", "XC1", SourceType.XTREAM.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-xt2", "XC2", SourceType.XTREAM.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-xt3", "XC3", SourceType.XTREAM.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-xt1",
                        sourceId = "src-xt1",
                        streamRef = StreamFieldCipher(secrets1.streamStorageKey).seal("xtream:live:101.ts"),
                        title = "Channel One",
                    ),
                    ChannelEntity(
                        channelId = "ch-xt2",
                        sourceId = "src-xt2",
                        streamRef = StreamFieldCipher(secrets2.streamStorageKey).seal("xtream:live:102.ts"),
                        title = "Channel Two",
                    ),
                    ChannelEntity(
                        channelId = "ch-xt3",
                        sourceId = "src-xt3",
                        streamRef = StreamFieldCipher(secrets3.streamStorageKey).seal("xtream:live:103.ts"),
                        title = "Channel Three",
                    ),
                ),
            )
            val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = true)

            val t1Start = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording("rec_d26_third", "ch-xt1", "src-xt1", "Channel One", "g", "f1", "Show 1", t1Start - 200L, t1Start + 3_500L, Recording.SCHEDULED),
            )
            val res1 = executor.executeRecording("rec_d26_third", showToast = false)
            assertTrue("Expected third Xtream host to capture media: ${res1.detail}", res1.success)
            assertEquals(Recording.COMPLETE, res1.finalStatus)
            assertTrue("Expected failover to hit primary, backup, and 3rd extra host", extraHits.get() >= 1)

            val prevExtraHits = extraHits.get()
            val t2Start = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording("rec_d26_extra_only", "ch-xt2", "src-xt2", "Channel Two", "g", "f2", "Show 2", t2Start - 200L, t2Start + 3_500L, Recording.SCHEDULED),
            )
            val res2 = executor.executeRecording("rec_d26_extra_only", showToast = false)
            assertTrue("Expected extras-only Xtream host to succeed when backupBaseUrl is blank: ${res2.detail}", res2.success)
            assertTrue(extraHits.get() > prevExtraHits)

            val pBeforeExhaust = primaryHits.get()
            val bBeforeExhaust = backupHits.get()
            val t3Start = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording("rec_d26_exhaust", "ch-xt3", "src-xt3", "Channel Three", "g", "f3", "Show 3", t3Start - 200L, t3Start + 10_000L, Recording.SCHEDULED),
            )
            val res3 = executor.executeRecording("rec_d26_exhaust", showToast = false)
            assertFalse("Exhausted primary+backup must fail cleanly", res3.success)
            assertEquals(Recording.FAILED, res3.finalStatus)
            assertEquals("Primary must be attempted once before moving on", pBeforeExhaust + 1, primaryHits.get())
            assertEquals("Backup must be attempted at most once without infinite loop", bBeforeExhaust + 1, backupHits.get())
        } finally {
            db.close()
            running.set(false)
            runCatching { deadPrimaryServer.close() }
            runCatching { deadBackupServer.close() }
            runCatching { goodExtraServer.close() }
            t1.join(1_000L)
            t2.join(1_000L)
            t3.join(1_000L)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun d26DvrExecutorFailsOverAcrossPeerChannelDnsMirrors() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d26-peer-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val creds = DesktopCredentialStore(DesktopPlatformPaths.detect(tempDir))

        val deadServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val peerBackupServer = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val running = AtomicBoolean(true)
        val chunk = tsChunk()

        val tDead = Thread {
            while (running.get() && !deadServer.isClosed) {
                val sock = runCatching { deadServer.accept() }.getOrNull() ?: break
                sock.use {
                    runCatching {
                        val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        it.getOutputStream().write(
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        it.getOutputStream().flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val tGood = Thread {
            while (running.get() && !peerBackupServer.isClosed) {
                val sock = runCatching { peerBackupServer.accept() }.getOrNull() ?: break
                Thread {
                    sock.use { client ->
                        runCatching {
                            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val out = client.getOutputStream()
                            out.write(
                                "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.flush()
                            while (running.get()) {
                                out.write(chunk)
                                out.flush()
                                Thread.sleep(60L)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val primarySecrets = SourceSecrets(playlistUrl = "http://127.0.0.1:${deadServer.localPort}/list.m3u")
            val peerSecrets = SourceSecrets(
                xtreamBaseUrl = "http://127.0.0.1:${deadServer.localPort}",
                xtreamBackupBaseUrl = "http://127.0.0.1:${peerBackupServer.localPort}",
                xtreamUsername = "peeru",
                xtreamPassword = "peerp",
                streamStorageKey = StreamFieldCipher.newKey(),
            )
            creds.setSecrets("src-p1", primarySecrets)
            creds.setSecrets("src-p2", peerSecrets)
            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-p1", "Primary", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-p2", "PeerXC", SourceType.XTREAM.name, ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-primary",
                        sourceId = "src-p1",
                        streamRef = "http://127.0.0.1:${deadServer.localPort}/dead.ts",
                        canonicalKey = "sports_hd",
                        title = "Sports HD",
                    ),
                    ChannelEntity(
                        channelId = "ch-peer",
                        sourceId = "src-p2",
                        streamRef = StreamFieldCipher(peerSecrets.streamStorageKey).seal("xtream:live:202.ts"),
                        canonicalKey = "sports_hd",
                        title = "Sports HD Peer",
                    ),
                ),
            )
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-primary", backupChannelId = "ch-peer"))
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording("rec_d26_peer", "ch-primary", "src-p1", "Sports HD", "Sports", "sports_hd", "Big Match", now - 200L, now + 5_000L, Recording.SCHEDULED),
            )

            val res = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = true)
                .executeRecording("rec_d26_peer", showToast = false)
            assertTrue("Expected peer backup DNS index 1 to succeed: ${res.detail}", res.success)
            assertEquals(Recording.COMPLETE, res.finalStatus)
        } finally {
            db.close()
            running.set(false)
            runCatching { deadServer.close() }
            runCatching { peerBackupServer.close() }
            tDead.join(1_000L)
            tGood.join(1_000L)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun d48CompanionAppliesTransactionalTrimsAndConfirmsCommittedScheduleOnRetry() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d48-companion-").toFile()
        val clockMs = AtomicLong(10_000_000L)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val failNextTaskForId = AtomicBoolean(false)
        val schedulerEntered = CountDownLatch(1)
        val releaseScheduler = CountDownLatch(1)
        val scheduledCalls = CopyOnWriteArrayList<Pair<String, Long>>()
        val deletedCalls = CopyOnWriteArrayList<String>()

        val scheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String) = "DVR_$recordingId"
            override fun logonRecoveryTaskName() = "DVR_Recovery"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> {
                if (failNextTaskForId.get() && recordingId == "rec_b_fail_task") {
                    schedulerEntered.countDown()
                    releaseScheduler.await(5, TimeUnit.SECONDS)
                    return Result.failure(IllegalStateException("Simulated Task Scheduler failure"))
                }
                scheduledCalls.add(recordingId to startEpochMs)
                return Result.success(taskName)
            }
            override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
            override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = true
            override fun deleteTask(taskName: String): Boolean {
                deletedCalls.add(taskName)
                return true
            }
        }

        val server = LanDvrCompanionServer(
            paths = paths,
            scheduler = scheduler,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = true,
            nowMsProvider = { clockMs.get() },
        )

        val base = clockMs.get()
        val aStart = base + 300_000L
        val aEndWithPad = base + 900_000L
        val aEndTrimmed = base + 600_000L
        val bStart = base + 600_000L
        val bEnd = base + 1_200_000L

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-1", "M3U", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name, maxConnections = 1, enabled = true),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity("ch-1", "src-1", "http://203.0.113.10/ch1.ts", canonicalKey = "ch1", title = "Channel 1", bucket = "Sports"),
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec_a",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "Channel 1",
                    groupKey = "Sports",
                    feedKey = "ch1",
                    title = "First Match",
                    startMs = aStart,
                    endMs = aEndWithPad,
                    prePaddingMinutes = 5,
                    postPaddingMinutes = 5,
                    status = Recording.SCHEDULED,
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec_blocker",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "Channel 1",
                    groupKey = "Sports",
                    feedKey = "ch1",
                    title = "Existing Blocker",
                    startMs = base + 1_500_000L,
                    endMs = base + 2_100_000L,
                    status = Recording.SCHEDULED,
                ),
            )
        } finally {
            db.close()
        }

        try {
            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val apiBase = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, apiBase, server.pairingSecret())
            fun companionGet(path: String): String = client.newCall(
                Request.Builder().url("$apiBase$path").header("Authorization", "Bearer $bearer").build(),
            ).execute().use { response ->
                assertEquals(200, response.code)
                response.body!!.string()
            }
            val status = Json.parseToJsonElement(companionGet("/api/dvr/status")).jsonObject
            assertEquals("true", status["atomicScheduleTrims"]!!.jsonPrimitive.content)
            fun readScheduleSnapshot() =
                Json.parseToJsonElement(companionGet("/api/dvr/recordings?confirmSchedule=true")).jsonArray
                    .associate { row -> row.jsonObject["id"]!!.jsonPrimitive.content to row.jsonObject }

            // 1. Conflict during schedule WITH a speculative trim on rec_a must ROLL BACK rec_a completely!
            val conflictWithTrimJson = """
                {
                  "id": "rec_conflict_rollback",
                  "channelId": "ch-1",
                  "sourceId": "src-1",
                  "title": "Blocked Show",
                  "startMs": ${base + 1_500_000L},
                  "endMs": ${base + 2_100_000L},
                  "trims": [
                    {
                      "recordingId": "rec_a",
                      "startMs": $aStart,
                      "endMs": $aEndTrimmed,
                      "trimStart": false,
                      "trimEnd": true,
                      "prePaddingMinutes": 0,
                      "postPaddingMinutes": 0
                    }
                  ]
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$apiBase/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(conflictWithTrimJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }
            val verifyAfterRollback = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val recA = verifyAfterRollback.recordingDao().find("rec_a")!!
                assertEquals("rec_a endMs must be rolled back after 409 conflict", aEndWithPad, recA.endMs)
                assertEquals("rec_a postPadding must be rolled back", 5, recA.postPaddingMinutes)
            } finally {
                verifyAfterRollback.close()
            }

            // 2. OS Task Scheduler failure after DB write must also roll back both rec_b_fail_task and rec_a!
            failNextTaskForId.set(true)
            val schedulerFailJson = """
                {
                  "id": "rec_b_fail_task",
                  "channelId": "ch-1",
                  "sourceId": "src-1",
                  "title": "Second Match",
                  "startMs": $bStart,
                  "endMs": $bEnd,
                  "trims": [
                    {
                      "recordingId": "rec_a",
                      "startMs": $aStart,
                      "endMs": $aEndTrimmed,
                      "trimStart": false,
                      "trimEnd": true,
                      "prePaddingMinutes": 0,
                      "postPaddingMinutes": 0
                    }
                  ]
                }
            """.trimIndent()
            val failingSchedule = CompletableFuture.supplyAsync {
                client.newCall(
                    Request.Builder()
                        .url("$apiBase/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(schedulerFailJson.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { it.code }
            }
            val pendingSnapshot = try {
                assertTrue(schedulerEntered.await(5, TimeUnit.SECONDS))
                val provisional = Json.parseToJsonElement(companionGet("/api/dvr/recordings")).jsonArray
                assertTrue(provisional.any { it.jsonObject["id"]!!.jsonPrimitive.content == "rec_b_fail_task" })
                CompletableFuture.supplyAsync { readScheduleSnapshot() }.also { snapshot ->
                    val waiting = runCatching { snapshot.get(250, TimeUnit.MILLISECONDS) }.exceptionOrNull()
                    assertTrue("Confirmation must wait for Windows scheduler completion", waiting is TimeoutException)
                }
            } finally {
                releaseScheduler.countDown()
            }
            assertEquals(500, failingSchedule.get(5, TimeUnit.SECONDS))
            val snapshotAfterRollback = pendingSnapshot.get(5, TimeUnit.SECONDS)
            assertFalse(snapshotAfterRollback.containsKey("rec_b_fail_task"))
            assertEquals(aEndWithPad, snapshotAfterRollback.getValue("rec_a")["endMs"]!!.jsonPrimitive.long)
            failNextTaskForId.set(false)
            val verifyAfterSchedFail = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                assertEquals(null, verifyAfterSchedFail.recordingDao().find("rec_b_fail_task"))
                val recA = verifyAfterSchedFail.recordingDao().find("rec_a")!!
                assertEquals(aEndWithPad, recA.endMs)
                assertEquals(5, recA.postPaddingMinutes)
            } finally {
                verifyAfterSchedFail.close()
            }

            // 3. Valid atomic schedule + trim succeeds with 201 and returns appliedTrims preserving untrimmed prePaddingMinutes!
            val validTrimJson = """
                {
                  "id": "rec_b_ok",
                  "channelId": "ch-1",
                  "sourceId": "src-1",
                  "title": "Second Match",
                  "startMs": $bStart,
                  "endMs": $bEnd,
                  "prePaddingMinutes": 0,
                  "postPaddingMinutes": 10,
                  "applyPadding": false,
                  "trims": [
                    {
                      "recordingId": "rec_a",
                      "startMs": $aStart,
                      "endMs": $aEndTrimmed,
                      "trimStart": false,
                      "trimEnd": true,
                      "prePaddingMinutes": 0,
                      "postPaddingMinutes": 0
                    }
                  ]
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$apiBase/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(validTrimJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(201, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals("rec_b_ok", obj["id"]!!.jsonPrimitive.content)
                assertEquals("Sports", obj["groupKey"]!!.jsonPrimitive.content)
                assertEquals("ch1", obj["feedKey"]!!.jsonPrimitive.content)
                assertEquals(10, obj["postPaddingMinutes"]!!.jsonPrimitive.int)
                val trims = obj["appliedTrims"]!!.jsonArray
                assertEquals(1, trims.size)
                val trimmedA = trims[0].jsonObject
                assertEquals("rec_a", trimmedA["id"]!!.jsonPrimitive.content)
                assertEquals(aEndTrimmed, trimmedA["endMs"]!!.jsonPrimitive.long)
                assertEquals("Untrimmed prePadding must be preserved", 5, trimmedA["prePaddingMinutes"]!!.jsonPrimitive.int)
                assertEquals("Trimmed postPadding must be updated", 0, trimmedA["postPaddingMinutes"]!!.jsonPrimitive.int)
            }

            val scheduledAfterCommit = scheduledCalls.toList()
            val deletedAfterCommit = deletedCalls.toList()
            val committedSnapshot = readScheduleSnapshot()
            assertEquals(bEnd, committedSnapshot.getValue("rec_b_ok")["endMs"]!!.jsonPrimitive.long)
            assertEquals(aEndTrimmed, committedSnapshot.getValue("rec_a")["endMs"]!!.jsonPrimitive.long)
            for (retryId in listOf("rec_b_ok", "rec_b_retry")) {
                client.newCall(
                    Request.Builder()
                        .url("$apiBase/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(validTrimJson.replace("rec_b_ok", retryId).toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { response ->
                    assertEquals(200, response.code)
                    val receipt = Json.parseToJsonElement(response.body!!.string()).jsonObject
                    assertEquals("rec_b_ok", receipt["id"]!!.jsonPrimitive.content)
                    assertEquals(committedSnapshot.getValue("rec_a"), receipt["appliedTrims"]!!.jsonArray.single().jsonObject)
                }
            }
            assertEquals(scheduledAfterCommit, scheduledCalls.toList())
            assertEquals(deletedAfterCommit, deletedCalls.toList())
            assertEquals(committedSnapshot, readScheduleSnapshot())

            // 4. Standalone same-ID reschedule accepts normalized title differences
            val sameIdNormalizedTitle = """
                {
                  "id": "rec_b_ok",
                  "channelId": "ch-1",
                  "sourceId": "src-1",
                  "title": "Second Match!",
                  "startMs": $bStart,
                  "endMs": ${bEnd - 60_000L},
                  "prePaddingMinutes": 0,
                  "postPaddingMinutes": 9
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$apiBase/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(sameIdNormalizedTitle.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(bEnd - 60_000L, obj["endMs"]!!.jsonPrimitive.long)
            }

            // 5. Parental access enforcement on standalone same-ID reschedule (403)
            val parentalControls = ParentalControls(prefs.openParentalStore(paths))
            parentalControls.setPin("1234")
            parentalControls.save(ParentRules(enabled = true, lockReplays = true, groups = setOf("Sports")))
            client.newCall(
                Request.Builder()
                    .url("$apiBase/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(sameIdNormalizedTitle.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code)
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }
}
