package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class Wave3BDvrCompanionTest {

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
    fun daemonSessionBindsCompanionPortBeforeMdnsAndSupervisedRecoveryAndAbortsOnBindFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val order = CopyOnWriteArrayList<String>()
            val recoveryDone = CompletableDeferred<Unit>()
            val handles = DvrAgentRunner.startDaemonSession(
                scope = scope,
                companionFactory = {
                    object : DvrAgentRunner.DaemonCompanionHandle {
                        override val fingerprint: String = "AABBCCDD"
                        override fun start(): Int {
                            order.add("companion_start")
                            return 44991
                        }
                        override fun close() {
                            order.add("companion_close")
                        }
                    }
                },
                mdnsFactory = { port, fp ->
                    assertEquals(44991, port)
                    assertEquals("AABBCCDD", fp)
                    object : DvrAgentRunner.DaemonMdnsHandle {
                        override fun start() {
                            order.add("mdns_start:$port")
                        }
                        override fun close() {
                            order.add("mdns_close")
                        }
                    }
                },
                recoverAction = {
                    order.add("recover")
                    recoveryDone.complete(Unit)
                },
            )
            withTimeout(5_000L) { recoveryDone.await() }
            assertEquals(44991, handles.boundPort)
            assertEquals("companion_start", order[0])
            assertTrue(order.indexOf("mdns_start:44991") > order.indexOf("companion_start"))
            assertTrue(order.indexOf("recover") > order.indexOf("companion_start"))

            // Failure case: boundPort == 0 or start() exception must NEVER start mDNS or recovery!
            for (badResult in listOf(0, -1)) {
                val failOrder = CopyOnWriteArrayList<String>()
                var mdnsCreated = false
                var recovered = false
                var threw = false
                try {
                    DvrAgentRunner.startDaemonSession(
                        scope = scope,
                        companionFactory = {
                            object : DvrAgentRunner.DaemonCompanionHandle {
                                override val fingerprint: String = "FP"
                                override fun start(): Int {
                                    failOrder.add("start:$badResult")
                                    return badResult
                                }
                                override fun close() {
                                    failOrder.add("close")
                                }
                            }
                        },
                        mdnsFactory = { _, _ ->
                            mdnsCreated = true
                            object : DvrAgentRunner.DaemonMdnsHandle {
                                override fun start() {}
                                override fun close() {}
                            }
                        },
                        recoverAction = {
                            recovered = true
                        },
                    )
                } catch (_: IllegalStateException) {
                    threw = true
                }
                assertTrue("Expected bind failure exception for port $badResult", threw)
                assertFalse("mDNS must never start when companion port invalid", mdnsCreated)
                assertFalse("Recovery must never start when companion port invalid", recovered)
                assertEquals(listOf("start:$badResult", "close"), failOrder.toList())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun linuxSystemdSchedulerUsesNoBlockAndBoundedTimeoutAndOutput() {
        val tempDir = Files.createTempDirectory("dialbird-systemd-bound-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val cmds = ArrayList<List<String>>()
            val scheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = File(tempDir, "units"),
                commandRunner = { cmd ->
                    cmds.add(cmd)
                    Result.success("OK")
                },
                processTimeoutSeconds = 1L,
                maxOutputBytes = 64,
            )

            val taskName = scheduler.recordingTaskName("rec_noblock_1")
            assertTrue(scheduler.runTaskNow(taskName).isSuccess)
            assertTrue(cmds.any { it == listOf("systemctl", "--user", "start", "--no-block", "$taskName.service") })

            assertTrue(scheduler.deleteTask(taskName))
            assertTrue(cmds.any { it == listOf("systemctl", "--user", "disable", "--now", "--no-block", "$taskName.timer") })
            assertTrue(cmds.any { it == listOf("systemctl", "--user", "stop", "--no-block", "$taskName.service") })

            // Real bounded process execution using Java itself (cross-OS, zero systemctl dependency).
            val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
            val javaBin = File(System.getProperty("java.home"), if (isWin) "bin/java.exe" else "bin/java").absolutePath
            val cp = System.getProperty("java.class.path")

            // 1. Subprocess that sleeps longer than 1s timeout without closing stdout must time out cleanly.
            val realProcScheduler = LinuxSystemdScheduler(
                paths = paths,
                processTimeoutSeconds = 1L,
                maxOutputBytes = 64,
            )
            val startNs = System.nanoTime()
            val timeoutRes = realProcScheduler.executeBoundedProcess(
                listOf(javaBin, "-cp", cp, HangHelperMain::class.java.name, "hang"),
            )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Expected timeout failure", timeoutRes.isFailure)
            assertTrue("Expected timeout error message, got ${timeoutRes.exceptionOrNull()}",
                timeoutRes.exceptionOrNull()?.message?.contains("timed out") == true)
            assertTrue("Timeout should complete promptly (<8s), took ${elapsedMs}ms", elapsedMs < 8_000L)

            // 2. Subprocess that emits way more than maxOutputBytes=64 must be bounded + marked [truncated].
            val spamRes = realProcScheduler.executeBoundedProcess(
                listOf(javaBin, "-cp", cp, HangHelperMain::class.java.name, "spam"),
                timeoutSeconds = 10L,
                maxOutputBytes = 64,
            )
            assertTrue("Expected spam command success: ${spamRes.exceptionOrNull()}", spamRes.isSuccess)
            val text = spamRes.getOrThrow()
            assertTrue("Expected [truncated] marker in '$text'", text.contains("[truncated]"))
            assertTrue("Expected bounded output length <= 128, got ${text.length}", text.length <= 128)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionServerRewritesHlsPlaylistsServesSiblingSegmentsAndEnforcesContainmentAndSameOriginAuth() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-companion-hls-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        )
        try {
            val recId = "rec_hls_1"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val sessionDir = File(recDir, "session-1").apply { mkdirs() }
            val variantsDir = File(sessionDir, "variants").apply { mkdirs() }

            // Sensitive sibling outside recording directory (must NEVER be reachable).
            File(tempDir, "outside-secret.ts").writeText("SECRET_OUTSIDE")

            val keyBytes = ByteArray(16) { idx -> (idx + 1).toByte() }
            val initBytes = ByteArray(64) { 0x66 }
            val segBytes = ByteArray(376) { idx -> if (idx % 188 == 0) 0x47 else 0x22 }
            File(sessionDir, "enc.key").writeBytes(keyBytes)
            File(sessionDir, "init.mp4").writeBytes(initBytes)
            File(variantsDir, "seg_0001.ts").writeBytes(segBytes)

            File(sessionDir, "index.m3u8").writeText(
                """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                #EXT-X-MAP:URI="./init.mp4"
                #EXT-X-STREAM-INF:BANDWIDTH=2500000
                variants/720p.m3u8
                #EXTINF:4.0,
                ../../outside-secret.ts
                #EXTINF:4.0,
                lua:os.execute("id")
                """.trimIndent(),
                Charsets.UTF_8,
            )
            File(variantsDir, "720p.m3u8").writeText(
                """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.0,
                seg_0001.ts
                #EXT-X-ENDLIST
                """.trimIndent(),
                Charsets.UTF_8,
            )

            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.recordingDao().upsert(
                    Recording(
                        id = recId,
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "News HD",
                        groupKey = "News",
                        feedKey = "news",
                        title = "HLS DVR Show",
                        startMs = 1000L,
                        endMs = 5000L,
                        status = Recording.COMPLETE,
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val secret = server.pairingSecret()
            val bearer = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/pair")
                    .post("""{"label":"AppleTV","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
            }

            // 1. Master/top playlist rewritten to canonical same-origin /stream/<path> routes, unsafe entries stripped.
            val topPlaylist = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string()
            }
            assertTrue(topPlaylist.contains("URI=\"/api/dvr/recordings/$recId/stream/enc.key?part=0\""))
            assertTrue(topPlaylist.contains("URI=\"/api/dvr/recordings/$recId/stream/init.mp4?part=0\""))
            assertTrue(topPlaylist.contains("/api/dvr/recordings/$recId/stream/variants/720p.m3u8?part=0"))
            assertFalse(topPlaylist.contains("outside-secret"))
            assertFalse(topPlaylist.contains("lua:"))

            // 2. Variant playlist rewritten relative to variants/ subdir.
            val variantPlaylist = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/variants/720p.m3u8?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string()
            }
            assertTrue(variantPlaylist.contains("/api/dvr/recordings/$recId/stream/variants/seg_0001.ts?part=0"))

            // 3. Sibling key, init, and byte-range segment work via both /stream/<rel> and /stream/file?path=<rel>.
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/enc.key?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(16, resp.body!!.bytes().size)
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/file?part=0&path=init.mp4")
                    .header("Authorization", "Bearer $bearer")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(64, resp.body!!.bytes().size)
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/variants/seg_0001.ts?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .header("Range", "bytes=0-187")
                    .build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                val bytes = resp.body!!.bytes()
                assertEquals(188, bytes.size)
                assertEquals(0x47, bytes[0].toInt() and 0xFF)
            }

            // 4. Traversal & unauthenticated checks fail closed.
            for (badPath in listOf(
                "/api/dvr/recordings/$recId/stream/file?part=0&path=../../outside-secret.ts",
                "/api/dvr/recordings/$recId/stream/..%2F..%2Foutside-secret.ts?part=0",
                "/api/dvr/recordings/$recId/stream/file?part=0&path=/etc/passwd",
            )) {
                client.newCall(
                    Request.Builder()
                        .url("$base$badPath")
                        .header("Authorization", "Bearer $bearer")
                        .build(),
                ).execute().use { resp ->
                    assertEquals("Expected 403 for traversal '$badPath'", 403, resp.code)
                }
            }
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/enc.key?part=0")
                    .build(),
            ).execute().use { resp -> assertEquals(401, resp.code) }

            // 5. Same-origin auth forwarding & remote HLS playlist canonicalization helpers.
            val authHdrs = mapOf("Authorization" to "Bearer tok", "Cookie" to "c=1", "Accept" to "*/*")
            val sameOriginHdrs = LanDvrCompanionServer.filterForwardHeadersForOrigin(
                targetUrl = "https://192.168.1.50:443/seg.ts",
                allowedOriginUrl = "https://192.168.1.50/master.m3u8",
                headers = authHdrs,
            )
            assertEquals("Bearer tok", sameOriginHdrs["Authorization"])
            assertEquals("c=1", sameOriginHdrs["Cookie"])

            val crossOriginHdrs = LanDvrCompanionServer.filterForwardHeadersForOrigin(
                targetUrl = "https://cdn.other.example/seg.ts",
                allowedOriginUrl = "https://192.168.1.50/master.m3u8",
                headers = authHdrs,
            )
            assertNull(crossOriginHdrs["Authorization"])
            assertNull(crossOriginHdrs["Cookie"])
            assertEquals("*/*", crossOriginHdrs["Accept"])

            val remoteRewritten = LanDvrCompanionServer.rewriteRemoteHlsPlaylist(
                manifestText = """
                    #EXTM3U
                    #EXTINF:4.0,
                    sub/../seg1.ts
                    #EXTINF:4.0,
                    https://cdn.other.example/seg2.ts
                    #EXTINF:4.0,
                    file:///etc/shadow
                """.trimIndent(),
                playlistBaseUrl = "https://192.168.1.50/hls/master.m3u8",
                allowedOriginUrl = "https://192.168.1.50:443/hls/master.m3u8",
                rewriteSameOriginTarget = { url -> "PROXY($url)" },
            )
            assertTrue(remoteRewritten.contains("PROXY(https://192.168.1.50/hls/seg1.ts)"))
            assertTrue(remoteRewritten.contains("https://cdn.other.example/seg2.ts"))
            assertFalse(remoteRewritten.contains("file://"))
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionHandleScheduleSupportsSameIdScheduledPaddingTrimAndPreserves409Conflicts() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-companion-trim-").toFile()
        val clockMs = AtomicLong(5_000_000L)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()

        val scheduledStarts = CopyOnWriteArrayList<Pair<String, Long>>()
        val deletedIds = CopyOnWriteArrayList<String>()
        val fakeScheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String): String = "task_$recordingId"
            override fun logonRecoveryTaskName(): String = "recovery"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> {
                scheduledStarts.add(recordingId to startEpochMs)
                return Result.success(taskName)
            }
            override fun registerLogonRecoveryTask(): Result<String> = Result.success("recovery")
            override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = true
            override fun deleteTask(taskName: String): Boolean = true
            override fun deleteRecordingTask(recordingId: String): Boolean {
                deletedIds.add(recordingId)
                return true
            }
        }

        val server = LanDvrCompanionServer(
            paths = paths,
            scheduler = fakeScheduler,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = true,
            nowMsProvider = { clockMs.get() },
        )
        try {
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "M3U",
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
                            streamRef = "http://203.0.113.10/live/ch1.ts",
                            canonicalKey = "ch1_hd",
                            title = "Channel 1 HD",
                        ),
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = "active_busy_1",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Channel 1 HD",
                        groupKey = "News",
                        feedKey = "ch1_hd",
                        title = "Live Broadcast",
                        startMs = clockMs.get() - 5_000L,
                        endMs = clockMs.get() + 60_000L,
                        status = Recording.ACTIVE,
                        detail = "Recording...",
                        detailCode = RecordingDetailCodes.ACTIVE,
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val secret = server.pairingSecret()
            val bearer = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/pair")
                    .post("""{"label":"iPad","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
            }

            val id = "trim_sched_1"
            val start0 = clockMs.get() + 300_000L
            val end0 = clockMs.get() + 900_000L

            // 1. Create initial SCHEDULED recording -> 201
            val createJson = """
                {
                  "id":"$id",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Championship Game",
                  "startMs":$start0,
                  "endMs":$end0,
                  "prePaddingMinutes":5,
                  "postPaddingMinutes":5
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(createJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(201, resp.code)
            }
            assertEquals(listOf(id to start0), scheduledStarts.toList())
            assertTrue(deletedIds.isEmpty())

            // 2. Trim BOTH pre and post padding (startMs moved later, endMs moved earlier) -> 200 + rescheduled!
            val startTrim = start0 + 120_000L
            val endTrim = end0 - 120_000L
            val trimBothJson = """
                {
                  "id":"$id",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Championship Game",
                  "startMs":$startTrim,
                  "endMs":$endTrim,
                  "prePaddingMinutes":3,
                  "postPaddingMinutes":2
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(trimBothJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(id, obj["id"]!!.jsonPrimitive.content)
                assertEquals(startTrim, obj["startMs"]!!.jsonPrimitive.long)
                assertEquals(endTrim, obj["endMs"]!!.jsonPrimitive.long)
            }
            assertEquals(listOf(id), deletedIds.toList())
            assertEquals(listOf(id to start0, id to startTrim), scheduledStarts.toList())

            // 3. Trim ONLY post padding (startMs unchanged, endMs moved earlier) -> 200 without deleting/rescheduling!
            val endTrim2 = endTrim - 60_000L
            val trimEndOnlyJson = """
                {
                  "id":"$id",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Championship Game",
                  "startMs":$startTrim,
                  "endMs":$endTrim2,
                  "prePaddingMinutes":3,
                  "postPaddingMinutes":1
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(trimEndOnlyJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(endTrim2, obj["endMs"]!!.jsonPrimitive.long)
            }
            // No additional delete/reschedule since startMs did not change
            assertEquals(1, deletedIds.size)
            assertEquals(2, scheduledStarts.size)

            // Verify Room row persisted exact trimmed window & padding
            val checkDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val row = checkDb.recordingDao().find(id)!!
                assertEquals(startTrim, row.startMs)
                assertEquals(endTrim2, row.endMs)
                assertEquals(3, row.prePaddingMinutes)
                assertEquals(1, row.postPaddingMinutes)
            } finally {
                checkDb.close()
            }

            // 4. Attempting to EXPAND window with same id must still return 409 Conflict.
            val expandJson = """
                {
                  "id":"$id",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Championship Game",
                  "startMs":$startTrim,
                  "endMs":${endTrim2 + 60_000L},
                  "prePaddingMinutes":3,
                  "postPaddingMinutes":2
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(expandJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }

            // 5. Same-id trim on an ACTIVE recording must still return 409 Conflict.
            val trimActiveJson = """
                {
                  "id":"active_busy_1",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Live Broadcast",
                  "startMs":${clockMs.get() - 5_000L},
                  "endMs":${clockMs.get() + 30_000L}
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(trimActiveJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }

            // 6. Distinct id targeting occupied slot with trimmed window -> 409 Conflict.
            val distinctOverlapJson = """
                {
                  "id":"other_id_99",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Championship Game",
                  "startMs":$startTrim,
                  "endMs":${endTrim2 - 10_000L}
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(distinctOverlapJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }
}

object HangHelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "hang" -> {
                println("hanging...")
                System.out.flush()
                Thread.sleep(30_000L)
            }
            "spam" -> {
                val line = "X".repeat(512)
                repeat(400) {
                    println(line)
                }
                System.out.flush()
            }
        }
    }
}
