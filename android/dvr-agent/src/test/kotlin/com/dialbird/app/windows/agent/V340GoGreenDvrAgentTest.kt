package com.dialbird.app.windows.agent

import com.dialbird.app.vm.ProfileController
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class V340GoGreenDvrAgentTest {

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
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier(HostnameVerifier { _, _ -> true })
            .build()
    }

    private fun pairBearerToken(client: OkHttpClient, base: String, secret: String): String =
        client.newCall(
            Request.Builder()
                .url("$base/api/dvr/pair")
                .post("""{"label":"V340GoGreenTest","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute().use { resp ->
            assertEquals(200, resp.code)
            Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
        }

    // -------------------------------------------------------------------------
    // B060 + B069 + A08: Protected roots, PARTIAL preservation, unsafe stream URLs
    // -------------------------------------------------------------------------
    @Test
    fun windowsRecordingStorageRefusesProtectedRootsAndCompanionPreservesPartialAndRejectsUnsafeUrls() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-gogreen-dvr-").toFile()
        val clockMs = AtomicLong(5_000_000L)
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val customRoot = tempDir.resolve("custom-dvr-root").apply { mkdirs() }
            prefs.edit(commit = true) {
                putString(Recording.PREF_DVR_SAF_TREE_URI, customRoot.toURI().toString())
            }

            // Write an unrelated PARTIAL recording under customRoot that must NEVER be wiped
            val recPartialDir = File(customRoot, "rec_partial_keep").apply { mkdirs() }
            val partialMedia = File(recPartialDir, "stream.ts").apply { writeBytes(ByteArray(300_000) { 0x47 }) }

            val recMaliciousRoot = Recording(
                id = "rec_malicious",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News",
                groupKey = "News",
                feedKey = "news",
                title = "Malicious",
                startMs = 1000L,
                endMs = 2000L,
                safDocumentUri = customRoot.toURI().toString(),
            )
            assertFalse(
                "Configured custom root must NEVER qualify as per-recording dir",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(customRoot, recMaliciousRoot, paths, prefs),
            )
            assertFalse(
                "Parent directory of recordings root must NEVER qualify as per-recording dir",
                WindowsRecordingStorage.isVerifiedPerRecordingDir(tempDir, recMaliciousRoot, paths, prefs),
            )
            WindowsRecordingStorage.deleteLocalMedia(recMaliciousRoot, paths, prefs)
            assertTrue("Protected root and unrelated PARTIAL media must survive deleteLocalMedia", partialMedia.isFile)

            // Companion server must preserve PARTIAL recording & reject unsafe non-HTTP / metadata stream URLs (A08)
            val seedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                seedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "LAN",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                seedDb.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-1",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/ch1.ts",
                            canonicalKey = "ch1_hd",
                            title = "Channel One",
                        ),
                    ),
                )
                seedDb.recordingDao().upsert(
                    Recording(
                        id = "rec_partial_keep",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "Channel One",
                        groupKey = "News",
                        feedKey = "ch1_hd",
                        title = "Partial Show",
                        startMs = clockMs.get() - 60_000L,
                        endMs = clockMs.get() + 60_000L,
                        status = Recording.PARTIAL,
                        detail = "Partial",
                        detailCode = RecordingDetailCodes.PARTIAL,
                        safDocumentUri = recPartialDir.toURI().toString(),
                    ),
                )
            } finally {
                seedDb.close()
            }

            val scheduler = object : DesktopDvrScheduler {
                override fun recordingTaskName(recordingId: String, prefix: String) = "DVR_$recordingId"
                override fun logonRecoveryTaskName() = "DVR_Recovery"
                override fun scheduleRecordingTask(
                    recordingId: String,
                    startEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> = Result.success(taskName)
                override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
                override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
                override fun queryTaskExists(taskName: String): Boolean = true
                override fun deleteTask(taskName: String): Boolean = true
            }
            val server = LanDvrCompanionServer(
                paths = paths,
                scheduler = scheduler,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
            )
            try {
                seedCompanionOwner(paths)
                val port = server.start()
                val base = "https://127.0.0.1:$port"
                val client = createPinnedClient(server.fingerprint)
                val token = pairBearerToken(client, base, server.pairingSecret())

                // A08: Reject link-local / metadata / non-HTTP stream URL when scheduling
                val badPayload = """
                    {
                      "id": "rec_evil_url",
                      "channelId": "ch-1",
                      "sourceId": "src-1",
                      "title": "SSRF",
                      "streamUrl": "http://169.254.169.254/latest/meta-data",
                      "startMs": ${clockMs.get() + 120_000L},
                      "endMs": ${clockMs.get() + 240_000L}
                    }
                """.trimIndent()
                val evilReq = Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $token")
                    .post(badPayload.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(evilReq).execute().use { resp ->
                    assertTrue("Metadata/link-local DVR stream URL must be rejected (${resp.code})", resp.code in 400..499)
                }

                // B069: PARTIAL recording stays protected against overwrite
                val overwritePayload = """
                    {
                      "id": "rec_partial_keep",
                      "channelId": "ch-1",
                      "sourceId": "src-1",
                      "title": "Overwrite",
                      "startMs": ${clockMs.get() + 10_000L},
                      "endMs": ${clockMs.get() + 70_000L}
                    }
                """.trimIndent()
                val conflictReq = Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $token")
                    .post(overwritePayload.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(conflictReq).execute().use { resp ->
                    assertEquals(409, resp.code)
                }
                assertTrue(partialMedia.isFile)

                // Switch to a missing profile after pairing. The next request must reload policy.
                prefs.edit(commit = true) { putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "missing-profile") }
                client.newCall(conflictReq).execute().use { response -> assertEquals(403, response.code) }
                val list = Request.Builder().url("$base/api/dvr/recordings")
                    .header("Authorization", "Bearer $token").build()
                client.newCall(list).execute().use { response ->
                    assertEquals(200, response.code)
                    assertFalse(response.body!!.string().contains("rec_partial_keep"))
                }
                assertTrue(partialMedia.isFile)
            } finally {
                server.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lanDvrCompanionServerAutoSeedsDefaultEnforcesAdultPinLockReplaysKidsAndMissingProfile() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-gogreen-dvr-policy-").toFile()
        val clockMs = AtomicLong(5_000_000L)
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val parentalControls = ParentalControls(prefs.openParentalStore(paths))
            parentalControls.setPin("1234")
            parentalControls.save(ParentRules(enabled = true, blockAdult = true, lockReplays = false))

            val seedDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                seedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-1",
                        name = "LAN",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                seedDb.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "ch-fam",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/fam.ts",
                            canonicalKey = "fam_hd",
                            title = "Family News",
                            rawGroup = "News",
                            bucket = "News",
                        ),
                        ChannelEntity(
                            channelId = "ch-late",
                            sourceId = "src-1",
                            streamRef = "http://203.0.113.10/live/late.ts",
                            canonicalKey = "late_hd",
                            title = "Late Show",
                            rawGroup = "Late Night",
                            bucket = "Late Night",
                        ),
                    ),
                )
                seedDb.recordingDao().upsert(
                    Recording(
                        id = "rec_adult_visible",
                        channelId = "ch-fam",
                        sourceId = "src-1",
                        channelTitle = "Family News",
                        groupKey = "News",
                        feedKey = "fam_hd",
                        title = "Evening Brief",
                        startMs = clockMs.get() - 30_000L,
                        endMs = clockMs.get() - 10_000L,
                        status = Recording.COMPLETE,
                    ),
                )
                seedDb.recordingDao().upsert(
                    Recording(
                        id = "rec_late_blocked",
                        channelId = "ch-late",
                        sourceId = "src-1",
                        channelTitle = "Late Show",
                        groupKey = "Late Night",
                        feedKey = "late_hd",
                        title = "Blocked Late Show",
                        startMs = clockMs.get() - 25_000L,
                        endMs = clockMs.get() - 15_000L,
                        status = Recording.COMPLETE,
                    ),
                )
                seedDb.recordingDao().upsert(
                    Recording(
                        id = "rec_adult_title_blocked",
                        channelId = "ch-fam",
                        sourceId = "src-1",
                        channelTitle = "Family News",
                        groupKey = "News",
                        feedKey = "fam_hd",
                        title = "XXX Late Show",
                        startMs = clockMs.get() - 20_000L,
                        endMs = clockMs.get() - 12_000L,
                        status = Recording.COMPLETE,
                    ),
                )
                // Intentionally leave userProfileDao empty so start() exercises auto-seeding "default"
                assertTrue(seedDb.userProfileDao().getAll().isEmpty())
            } finally {
                seedDb.close()
            }

            val scheduler = object : DesktopDvrScheduler {
                override fun recordingTaskName(recordingId: String, prefix: String) = "DVR_$recordingId"
                override fun logonRecoveryTaskName() = "DVR_Recovery"
                override fun scheduleRecordingTask(
                    recordingId: String,
                    startEpochMs: Long,
                    taskName: String,
                    wakeToRun: Boolean,
                    allowLoopback: Boolean,
                ): Result<String> = Result.success(taskName)
                override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_Recovery")
                override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
                override fun queryTaskExists(taskName: String): Boolean = true
                override fun deleteTask(taskName: String): Boolean = true
            }
            val server = LanDvrCompanionServer(
                paths = paths,
                scheduler = scheduler,
                bindAddress = InetAddress.getByName("127.0.0.1"),
                requestedPort = 0,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
            )
            try {
                val port = server.start()
                val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                try {
                    val profiles = verifyDb.userProfileDao().getAll()
                    assertTrue("start() must auto-seed default profile", profiles.any { it.id == UserProfileEntity.DEFAULT_ID })
                    verifyDb.userProfileDao().upsert(
                        UserProfileEntity(
                            id = "prof-kids",
                            name = "Kids",
                            isKidsProfile = true,
                            allowedGroupsJson = """["Kids"]""",
                        ),
                    )
                } finally {
                    verifyDb.close()
                }

                val base = "https://127.0.0.1:$port"
                val client = createPinnedClient(server.fingerprint)
                val token = pairBearerToken(client, base, server.pairingSecret())

                fun postSchedule(id: String, channelId: String = "ch-fam", offsetMs: Long = 120_000L): Int {
                    val payload = """
                        {
                          "id": "$id",
                          "channelId": "$channelId",
                          "sourceId": "src-1",
                          "title": "News $id",
                          "startMs": ${clockMs.get() + offsetMs},
                          "endMs": ${clockMs.get() + offsetMs + 120_000L}
                        }
                    """.trimIndent()
                    return client.newCall(
                        Request.Builder()
                            .url("$base/api/dvr/recordings/schedule")
                            .header("Authorization", "Bearer $token")
                            .post(payload.toRequestBody("application/json".toMediaType()))
                            .build(),
                    ).execute().use { it.code }
                }

                fun getRecordings(): String = client.newCall(
                    Request.Builder()
                        .url("$base/api/dvr/recordings")
                        .header("Authorization", "Bearer $token")
                        .build(),
                ).execute().use {
                    assertEquals(200, it.code)
                    it.body!!.string()
                }

                // Adult PIN enabled with lockReplays=false -> schedule allowed (201) & allowed recording visible
                assertEquals(201, postSchedule("rec_adult_pin_ok"))
                assertTrue(getRecordings().contains("rec_adult_visible"))

                // lockReplays=true + blocked group ("Late Night") + blockAdult -> allowed recording stays visible/schedulable,
                // while blocked-group and adult-title recordings are hidden and scheduling blocked group returns 403
                parentalControls.save(ParentRules(enabled = true, blockAdult = true, lockReplays = true, groups = setOf("Late Night")))
                val listingWithPinLockReplays = getRecordings()
                assertTrue(listingWithPinLockReplays.contains("rec_adult_visible"))
                assertFalse(listingWithPinLockReplays.contains("rec_late_blocked"))
                assertFalse(listingWithPinLockReplays.contains("rec_adult_title_blocked"))
                assertEquals(201, postSchedule("rec_adult_lock_replays_ok", offsetMs = 300_000L))
                assertEquals(403, postSchedule("rec_late_group_blocked", channelId = "ch-late", offsetMs = 450_000L))

                // Switch to Kids profile -> 403 on schedule & recordings hidden
                prefs.edit(commit = true) { putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "prof-kids") }
                assertEquals(403, postSchedule("rec_kids_blocked", offsetMs = 600_000L))
                assertFalse(getRecordings().contains("rec_adult_visible"))

                // Switch to missing profile -> 403 on schedule & recordings hidden
                prefs.edit(commit = true) { putString(ProfileController.PREF_ACTIVE_PROFILE_ID, "missing-profile") }
                assertEquals(403, postSchedule("rec_missing_blocked", offsetMs = 750_000L))
                assertFalse(getRecordings().contains("rec_adult_visible"))
            } finally {
                server.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
