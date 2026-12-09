package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class V340RemediationDvrAgentTest {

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
                .post("""{"label":"V340Test","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
        }

    @Test
    fun windowsRecordingStorageRejectsSiblingPrefixBypassAndEnforcesStrictRootContainment() {
        val tempDir = Files.createTempDirectory("dialbird-v340-storage-contain-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val recId = "rec_1"

            val validRecDir = File(paths.recordingsDir, recId).apply { mkdirs() }
            val validPart = File(validRecDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }

            // Sibling root prefix bypass: recordings_evil/rec_1 (starts with recordingsDir name string-wise)
            val evilSiblingRoot = File(tempDir, "${paths.recordingsDir.name}_evil").apply { mkdirs() }
            val evilSiblingRootRecDir = File(evilSiblingRoot, recId).apply { mkdirs() }
            val evilSiblingRootPart = File(evilSiblingRootRecDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }

            // Sibling recording folder prefix bypass: recordings/rec_1_evil
            val evilSiblingRecDir = File(paths.recordingsDir, "${recId}_evil").apply { mkdirs() }
            val evilSiblingRecPart = File(evilSiblingRecDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }

            // Nested subfolder inside validRecDir (not a per-recording root)
            val nestedSessionDir = File(validRecDir, "session-1").apply { mkdirs() }

            // Traversal outside recordingsDir
            val traversalDir = File(paths.recordingsDir, "../${paths.recordingsDir.name}_evil/$recId")

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News",
                groupKey = "News",
                feedKey = "news",
                title = "News",
                startMs = 1000L,
                endMs = 2000L,
            )

            assertTrue(WindowsRecordingStorage.isVerifiedPerRecordingDir(validRecDir, rec, paths, prefs))
            assertFalse(
                "Sibling root prefix bypass must be rejected",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(evilSiblingRootRecDir, rec, paths, prefs),
            )
            assertFalse(
                "Traversal sibling prefix bypass must be rejected",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(traversalDir, rec, paths, prefs),
            )
            assertFalse(
                "Sibling recording folder rec_1_evil must be rejected for rec_1",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(evilSiblingRecDir, rec, paths, prefs),
            )
            assertFalse(
                "Nested session subdir must not qualify as per-recording root",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(nestedSessionDir, rec, paths, prefs),
            )
            assertFalse(
                "recordingsDir root itself must be rejected",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(paths.recordingsDir, rec, paths, prefs),
            )

            // Direct media file containment checks
            assertTrue(WindowsRecordingStorage.isVerifiedDirectMediaFile(validPart, rec, paths, prefs))
            assertFalse(
                "Media file inside sibling root prefix dir must be rejected",
                WindowsRecordingStorage.isVerifiedDirectMediaFile(evilSiblingRootPart, rec, paths, prefs),
            )
            assertFalse(
                "Media file inside sibling rec_1_evil dir must be rejected",
                WindowsRecordingStorage.isVerifiedDirectMediaFile(evilSiblingRecPart, rec, paths, prefs),
            )
            val evilDirectSiblingFile = File(paths.recordingsDir, "${recId}evil.ts").apply {
                writeBytes(ByteArray(512) { 0x47 })
            }
            assertFalse(
                "Direct file rec_1evil.ts must be rejected for rec_1",
                WindowsRecordingStorage.isVerifiedDirectMediaFile(evilDirectSiblingFile, rec, paths, prefs),
            )

            // deleteLocalMedia with malicious safDocumentUri pointing to sibling prefix bypass must NEVER delete siblings
            WindowsRecordingStorage.deleteLocalMedia(
                rec.copy(safDocumentUri = evilSiblingRootRecDir.toURI().toString()),
                paths,
                prefs,
            )
            assertTrue(evilSiblingRootPart.isFile)
            WindowsRecordingStorage.deleteLocalMedia(
                rec.copy(safDocumentUri = evilSiblingRecDir.toURI().toString()),
                paths,
                prefs,
            )
            assertTrue(evilSiblingRecPart.isFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsRecordingStorageCountsFmp4Mp4AndM4sInLocalMediaBytesAndChasePlayReady() {
        val tempDir = Files.createTempDirectory("dialbird-v340-fmp4-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val smbDisabled = SmbDvrConfig()
            val recId = "rec_fmp4_1"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val sessionDir = File(recDir, "session-1").apply { mkdirs() }

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "UHD Sports",
                groupKey = "Sports",
                feedKey = "uhd_sports",
                title = "fMP4 Broadcast",
                startMs = 1000L,
                endMs = 2000L,
            )

            // Write playlist + init.mp4 (2048 B) + seg_0001.m4s (100_000 B) -> below CHASE_PLAY_MIN_BYTES (262_144 B).
            File(sessionDir, "index.m3u8").writeText(
                """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:4
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:4.0,
                seg_0001.m4s
                """.trimIndent(),
                Charsets.UTF_8,
            )
            File(sessionDir, "init.mp4").writeBytes(ByteArray(2048) { 0x66 })
            File(sessionDir, "seg_0001.m4s").writeBytes(ByteArray(100_000) { 0x4D })

            assertEquals(102_048L, WindowsRecordingStorage.localMediaBytes(rec, paths, prefs))
            assertFalse(WindowsRecordingStorage.isChasePlayReady(rec, paths, smbDisabled, prefs))
            assertTrue(WindowsRecordingStorage.hasLocalMediaParts(rec, paths, prefs))

            // Add seg_0002.m4s (162_144 B) -> total 264_192 B >= CHASE_PLAY_MIN_BYTES.
            File(sessionDir, "seg_0002.m4s").writeBytes(ByteArray(162_144) { 0x53 })
            assertEquals(264_192L, WindowsRecordingStorage.localMediaBytes(rec, paths, prefs))
            assertTrue(WindowsRecordingStorage.isChasePlayReady(rec, paths, smbDisabled, prefs))

            // Standalone direct .mp4 recording via safDocumentUri is also counted and chase-play ready.
            val mp4File = File(paths.recordingsDir, "direct_fmp4.mp4").apply {
                writeBytes(ByteArray(Recording.CHASE_PLAY_MIN_BYTES.toInt()) { 0x6D })
            }
            val directRec = rec.copy(
                id = "rec_direct_mp4_1",
                safDocumentUri = mp4File.toURI().toString(),
            )
            assertEquals(Recording.CHASE_PLAY_MIN_BYTES, WindowsRecordingStorage.localMediaBytes(directRec, paths, prefs))
            assertTrue(WindowsRecordingStorage.isChasePlayReady(directRec, paths, smbDisabled, prefs))
            assertTrue(WindowsRecordingStorage.hasLocalMediaParts(directRec, paths, prefs))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionScheduleReturns409OnCollisionWithCompleteOrPartialRecording() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-409-saved-").toFile()
        val clockMs = AtomicLong(3_000_000L)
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
            val completeId = "rec_complete_1"
            val partialId = "rec_partial_1"
            val completeStart = clockMs.get() + 100_000L
            val completeEnd = clockMs.get() + 200_000L
            val partialStart = clockMs.get() + 300_000L
            val partialEnd = clockMs.get() + 400_000L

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
                            title = "Channel 1",
                        ),
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = completeId,
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Channel 1",
                        groupKey = "News",
                        feedKey = "ch1_hd",
                        title = "Saved Show",
                        startMs = completeStart,
                        endMs = completeEnd,
                        status = Recording.COMPLETE,
                        detail = "Saved",
                        detailCode = RecordingDetailCodes.COMPLETED,
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = partialId,
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Channel 1",
                        groupKey = "News",
                        feedKey = "ch1_hd",
                        title = "Partial Show",
                        startMs = partialStart,
                        endMs = partialEnd,
                        status = Recording.PARTIAL,
                        detail = "Partial",
                        detailCode = RecordingDetailCodes.PARTIAL,
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            val conflictPayloads = listOf(
                // Slot collision with COMPLETE (new id)
                """{"id":"new_for_complete_slot","channelId":"ch-1","sourceId":"src-1","title":"Saved Show","startMs":$completeStart,"endMs":$completeEnd}""",
                // ID collision with COMPLETE (new window)
                """{"id":"$completeId","channelId":"ch-1","sourceId":"src-1","title":"Overwrite Attempt","startMs":${clockMs.get() + 500_000L},"endMs":${clockMs.get() + 600_000L}}""",
                // Slot collision with PARTIAL (new id)
                """{"id":"new_for_partial_slot","channelId":"ch-1","sourceId":"src-1","title":"Partial Show","startMs":$partialStart,"endMs":$partialEnd}""",
                // ID collision with PARTIAL (new window)
                """{"id":"$partialId","channelId":"ch-1","sourceId":"src-1","title":"Overwrite Partial Attempt","startMs":${clockMs.get() + 700_000L},"endMs":${clockMs.get() + 800_000L}}""",
            )
            for (payload in conflictPayloads) {
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings/schedule")
                        .header("Authorization", "Bearer $bearer")
                        .post(payload.toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().use { resp ->
                    assertEquals("Expected 409 Conflict for payload $payload", 409, resp.code)
                }
            }

            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                assertEquals(Recording.COMPLETE, verifyDb.recordingDao().find(completeId)?.status)
                assertEquals(Recording.PARTIAL, verifyDb.recordingDao().find(partialId)?.status)
                assertNull(verifyDb.recordingDao().find("new_for_complete_slot"))
                assertNull(verifyDb.recordingDao().find("new_for_partial_slot"))
            } finally {
                verifyDb.close()
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionScheduleRollsBackDbInsertWhenOsSchedulerFails() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-sched-rollback-").toFile()
        val clockMs = AtomicLong(4_000_000L)
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val failScheduling = AtomicBoolean(true)

        val fakeScheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String): String = "DVR_$recordingId"
            override fun logonRecoveryTaskName(): String = "DVR_LogonRecovery"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> = if (failScheduling.get()) {
                Result.failure(IllegalStateException("Simulated OS scheduler failure"))
            } else {
                Result.success(taskName)
            }
            override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_LogonRecovery")
            override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = true
            override fun deleteTask(taskName: String): Boolean = true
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
                            title = "Channel 1",
                        ),
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            val port = server.start()
            val client = createPinnedClient(server.fingerprint)
            val base = "https://127.0.0.1:$port"
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            // 1. OS scheduler failure on fresh insert rolls back DB row and companion fallback cleanly.
            val failedId = "rec_sched_fail_1"
            val start0 = clockMs.get() + 300_000L
            val end0 = clockMs.get() + 600_000L
            val failPayload = """
                {
                  "id":"$failedId",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Should Rollback",
                  "startMs":$start0,
                  "endMs":$end0,
                  "streamUrl":"http://203.0.113.55/fallback.ts"
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(failPayload.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(500, resp.code)
            }

            val verifyDb1 = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                assertNull("DB insert must be rolled back on scheduler failure", verifyDb1.recordingDao().find(failedId))
            } finally {
                verifyDb1.close()
            }
            assertNull(
                "Companion fallback must be deleted on scheduler failure",
                WindowsRecordingStorage.readCompanionStreamFallback(paths, failedId),
            )

            // 2. When scheduler succeeds initially, then fails on same-id startMs trim update -> rolls back window!
            failScheduling.set(false)
            val updateId = "rec_sched_update_rollback"
            val createJson = """
                {
                  "id":"$updateId",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Rollback Update Show",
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
            ).execute().use { resp -> assertEquals(201, resp.code) }

            failScheduling.set(true)
            val trimJson = """
                {
                  "id":"$updateId",
                  "channelId":"ch-1",
                  "sourceId":"src-1",
                  "title":"Rollback Update Show",
                  "startMs":${start0 + 60_000L},
                  "endMs":${end0 - 60_000L},
                  "prePaddingMinutes":2,
                  "postPaddingMinutes":2
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(trimJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp -> assertEquals(500, resp.code) }

            val verifyDb2 = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val row = verifyDb2.recordingDao().find(updateId)
                assertNotNull(row)
                assertEquals(start0, row!!.startMs)
                assertEquals(end0, row.endMs)
            } finally {
                verifyDb2.close()
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionM3u8PlaylistRewritesRelativeUrisEvenWithRangeHeaderAnd404sOutOfRangePart() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-m3u8-range-part-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = LanDvrCompanionServer(
            paths = paths,
            bindAddress = InetAddress.getByName("127.0.0.1"),
            requestedPort = 0,
            allowLoopback = true,
            scheduleWindowsTasks = false,
        )
        try {
            val recId = "rec_hls_range_1"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val sessionDir = File(recDir, "session-1").apply { mkdirs() }
            val variantsDir = File(sessionDir, "variants").apply { mkdirs() }

            File(sessionDir, "init.mp4").writeBytes(ByteArray(64) { 0x66 })
            File(sessionDir, "seg_0001.m4s").writeBytes(ByteArray(256) { 0x4D })
            File(variantsDir, "seg_0001.ts").writeBytes(ByteArray(376) { idx -> if (idx % 188 == 0) 0x47 else 0x22 })

            File(sessionDir, "index.m3u8").writeText(
                """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-MAP:URI="init.mp4"
                #EXT-X-STREAM-INF:BANDWIDTH=3000000
                variants/720p.m3u8
                #EXTINF:4.0,
                seg_0001.m4s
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
                        title = "HLS Range Test",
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
            val bearer = pairBearerToken(client, base, server.pairingSecret())

            // 1. Range header on top .m3u8 still serves rewritten URIs (not raw file).
            val rewrittenWithRange = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .header("Range", "bytes=0-4095")
                    .build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertTrue(resp.header("Content-Range")?.startsWith("bytes 0-") == true)
                resp.body!!.string()
            }
            assertTrue(rewrittenWithRange.contains("URI=\"/api/dvr/recordings/$recId/stream/init.mp4?part=0\""))
            assertTrue(rewrittenWithRange.contains("/api/dvr/recordings/$recId/stream/variants/720p.m3u8?part=0"))
            assertTrue(rewrittenWithRange.contains("/api/dvr/recordings/$recId/stream/seg_0001.m4s?part=0"))
            assertFalse(rewrittenWithRange.contains("URI=\"init.mp4\""))

            // 2. Partial slice Range on variant .m3u8 returns exact byte slice of rewritten playlist.
            val fullVariant = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/variants/720p.m3u8?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.bytes()
            }
            val sliceVariant = client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/$recId/stream/variants/720p.m3u8?part=0")
                    .header("Authorization", "Bearer $bearer")
                    .header("Range", "bytes=0-63")
                    .build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                resp.body!!.bytes()
            }
            assertEquals(64, sliceVariant.size)
            assertArrayEquals(fullVariant.copyOfRange(0, 64), sliceVariant)
            assertTrue(
                String(fullVariant, Charsets.UTF_8)
                    .contains("/api/dvr/recordings/$recId/stream/variants/seg_0001.ts?part=0"),
            )

            // 3. Out-of-range / invalid part indices return HTTP 404.
            for (badPart in listOf("1", "99", "-1", "abc")) {
                client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings/$recId/stream?part=$badPart")
                        .header("Authorization", "Bearer $bearer")
                        .build(),
                ).execute().use { resp ->
                    assertEquals("Expected 404 for part=$badPart", 404, resp.code)
                }
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsDvrExecutorRecoverWiresReconcileRecordingTasksAndPreservesActiveAndRecovery() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-reconcile-wire-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val fakeAgent = File(tempDir, "bin/dialbird-dvr-agent").apply {
            parentFile.mkdirs()
            writeText("stub")
        }
        val winTasks = linkedSetOf(
            "\\Dialbird\\DVR_rec_future",
            "\\Dialbird\\DVR_rec_missed",
            "\\Dialbird\\DVR_orphan_1",
            "\\Dialbird\\DVR_orphan_2",
            "\\Dialbird\\DVR_LogonRecovery",
        )
        val commands = CopyOnWriteArrayList<List<String>>()
        val winScheduler = WindowsTaskScheduler(
            paths = paths,
            agentExeOverride = fakeAgent,
            commandRunner = { cmd ->
                commands.add(cmd)
                when {
                    "/Query" in cmd && "CSV" in cmd -> {
                        val csv = winTasks.joinToString("\n") { "\"$it\",\"12/5/2026 10:00:00 AM\",\"Ready\"" }
                        Result.success(csv)
                    }
                    "/Query" in cmd && "/TN" in cmd -> {
                        val tn = cmd[cmd.indexOf("/TN") + 1]
                        if (tn in winTasks) Result.success("SUCCESS")
                        else Result.failure(IllegalStateException("ERROR: The system cannot find the file specified."))
                    }
                    "/Create" in cmd && "/TN" in cmd -> {
                        val tn = cmd[cmd.indexOf("/TN") + 1]
                        winTasks.add(tn)
                        Result.success("SUCCESS")
                    }
                    "/Delete" in cmd && "/TN" in cmd -> {
                        val tn = cmd[cmd.indexOf("/TN") + 1]
                        if (winTasks.remove(tn)) Result.success("SUCCESS")
                        else Result.failure(IllegalStateException("ERROR: The system cannot find the file specified."))
                    }
                    else -> Result.success("SUCCESS")
                }
            },
        )

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val activeLock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_active_held")
        try {
            assertNotNull(activeLock)
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording(
                    id = "rec_future",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "Ch 1",
                    groupKey = "News",
                    feedKey = "ch1",
                    title = "Future Show",
                    startMs = now + 600_000L,
                    endMs = now + 900_000L,
                    status = Recording.SCHEDULED,
                    detail = "Scheduled",
                    detailCode = RecordingDetailCodes.SCHEDULED,
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec_missed",
                    channelId = "ch-2",
                    sourceId = "src-1",
                    channelTitle = "Ch 2",
                    groupKey = "News",
                    feedKey = "ch2",
                    title = "Missed Show",
                    startMs = now - 60_000L,
                    endMs = now - 10_000L,
                    status = Recording.SCHEDULED,
                    detail = "Scheduled",
                    detailCode = RecordingDetailCodes.SCHEDULED,
                ),
            )
            db.recordingDao().upsert(
                Recording(
                    id = "rec_active_held",
                    channelId = "ch-3",
                    sourceId = "src-1",
                    channelTitle = "Ch 3",
                    groupKey = "Sports",
                    feedKey = "ch3",
                    title = "Active Live Recording",
                    startMs = now - 30_000L,
                    endMs = now + 300_000L,
                    status = Recording.ACTIVE,
                    detail = "Recording...",
                    detailCode = RecordingDetailCodes.ACTIVE,
                ),
            )

            val executor = WindowsDvrExecutor(paths = paths)
            val due = executor.recoverInterruptedAndReschedule(
                scheduler = winScheduler,
                showToast = false,
                dbOverride = db,
            )
            assertTrue("No recordings should be immediately due", due.isEmpty())

            // Reconcile must remove orphaned and missed tasks while preserving active/future/logon-recovery tasks.
            assertFalse("\\Dialbird\\DVR_orphan_1" in winTasks)
            assertFalse("\\Dialbird\\DVR_orphan_2" in winTasks)
            assertFalse("\\Dialbird\\DVR_rec_missed" in winTasks)
            assertTrue("\\Dialbird\\DVR_rec_future" in winTasks)
            assertTrue("\\Dialbird\\DVR_LogonRecovery" in winTasks)

            // Verify reconcileRecordingTasks queried CSV task list via schtasks.
            assertTrue(commands.any { "/Query" in it && "CSV" in it })

            // Lock-held active recording remains ACTIVE; missed recording transitions to FAILED.
            assertEquals(Recording.ACTIVE, db.recordingDao().find("rec_active_held")?.status)
            val missedRow = db.recordingDao().find("rec_missed")
            assertEquals(Recording.FAILED, missedRow?.status)
            assertEquals(RecordingDetailCodes.MISSED_WINDOW, missedRow?.detailCode)
        } finally {
            runCatching { activeLock?.close() }
            runCatching { db.close() }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun linuxAndMacSchedulersFallBackToPackagedDesktopLauncherWithDvrAgentFlag() {
        val tempDir = Files.createTempDirectory("dialbird-v340-launcher-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(File(tempDir, "data")).ensureDirectories()

            // 1. Linux packaged dialbird-desktop fallback when dialbird-dvr-agent is absent.
            val linuxBinDir = File(tempDir, "linux-opt/bin").apply { mkdirs() }
            val linuxLauncher = File(linuxBinDir, "dialbird-desktop").apply { writeText("stub") }
            val linuxUnitDir = File(tempDir, "systemd-user")
            val linuxScheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = linuxUnitDir,
                commandRunner = { Result.success("OK") },
                selfCommandProvider = { linuxLauncher },
            )
            val linuxResolved = linuxScheduler.resolveAgentCommand(allowJvmFallback = false)
            assertEquals(linuxLauncher.absolutePath, linuxResolved.command)
            assertEquals(listOf("--dvr-agent", "--data-dir", paths.rootDir.absolutePath), linuxResolved.baseArguments)

            val linuxSchedRes = linuxScheduler.scheduleRecordingTask(
                recordingId = "rec_pkg_linux_1",
                startEpochMs = System.currentTimeMillis() + 300_000L,
            )
            assertTrue(linuxSchedRes.isSuccess)
            val linuxServiceText = linuxScheduler.serviceUnitFile(linuxSchedRes.getOrThrow()).readText(Charsets.UTF_8)
            assertTrue(linuxServiceText.contains("--dvr-agent --data-dir"))
            assertTrue(linuxServiceText.contains("--record rec_pkg_linux_1"))

            // 2. macOS packaged DialbirdDesktop fallback when dialbird-dvr-agent is absent.
            val macBinDir = File(tempDir, "DialbirdDesktop.app/Contents/MacOS").apply { mkdirs() }
            val macLauncher = File(macBinDir, "DialbirdDesktop").apply { writeText("stub") }
            val macAgentsDir = File(tempDir, "LaunchAgents")
            val macScheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = macAgentsDir,
                commandRunner = { Result.success("OK") },
                selfCommandProvider = { macLauncher },
            )
            val macResolved = macScheduler.resolveAgentCommand(allowJvmFallback = false)
            assertEquals(macLauncher.absolutePath, macResolved.command)
            assertEquals(listOf("--dvr-agent", "--data-dir", paths.rootDir.absolutePath), macResolved.baseArguments)

            val macSchedRes = macScheduler.scheduleRecordingTask(
                recordingId = "rec_pkg_mac_1",
                startEpochMs = System.currentTimeMillis() + 300_000L,
            )
            assertTrue(macSchedRes.isSuccess)
            val macPlistText = macScheduler.plistFile(macSchedRes.getOrThrow()).readText(Charsets.UTF_8)
            assertTrue(macPlistText.contains("<string>${macLauncher.absolutePath}</string>"))
            assertTrue(macPlistText.contains("<string>--dvr-agent</string>"))
            assertTrue(macPlistText.contains("<string>--record</string>"))

            // 3. Standalone dialbird-dvr-agent takes precedence when present alongside DialbirdDesktop.
            val standaloneMacAgent = File(macBinDir, MacOsLaunchdScheduler.AGENT_BIN_NAME).apply { writeText("stub") }
            val standaloneResolved = macScheduler.resolveAgentCommand(allowJvmFallback = false)
            assertEquals(standaloneMacAgent.absolutePath, standaloneResolved.command)
            assertEquals(listOf("--data-dir", paths.rootDir.absolutePath), standaloneResolved.baseArguments)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mdnsCompanionAdvertiserConfiguresSocketOptionsAndBindsWithoutCrashing() {
        MdnsCompanionAdvertiser.createMulticastSocket(port = 0).use { sock ->
            assertTrue("Expected bound ephemeral UDP port > 0", sock.localPort > 0)
            assertTrue("Expected SO_REUSEADDR enabled", sock.reuseAddress)
            assertEquals(255, sock.timeToLive)
            assertEquals(1_500, sock.soTimeout)
        }
    }
}
