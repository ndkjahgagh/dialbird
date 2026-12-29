package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SourceSecrets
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class WindowsRecordingStorageAndScheduleTest {

    @Test
    fun recordingStorageSkipsLinkedSessionMediaAndPreservesItsTarget() {
        val sandbox = Files.createTempDirectory("dialbird-recording-session-")
        val paths = WindowsPlatformPaths.detect(sandbox.toFile()).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val recording = Recording(
            id = "rec_linked", channelId = "channel", sourceId = "source", channelTitle = "News",
            groupKey = "News", feedKey = "news", title = "News", startMs = 1000L, endMs = 2000L,
        )
        val root = Files.createDirectory(paths.recordingsDir.toPath().resolve(recording.id))
        val other = Files.createDirectory(sandbox.resolve("archived-session"))
        val archivePart = Files.write(other.resolve("part.ts"), ByteArray(Recording.MIN_VALID_TS_BYTES.toInt()))
        val session = root.resolve("session-1")
        try {
            if (com.sun.jna.Platform.isWindows()) {
                val process = ProcessBuilder(
                    "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "New-Item -ErrorAction Stop -ItemType Junction -Path \$env:DVR_TEST_SESSION -Target \$env:DVR_TEST_ARCHIVE | Out-Null",
                ).apply {
                    environment()["DVR_TEST_SESSION"] = session.toString()
                    environment()["DVR_TEST_ARCHIVE"] = other.toString()
                }.redirectErrorStream(true).start()
                try {
                    assertTrue("Timed out creating a test junction", process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(process.inputStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
                } finally {
                    process.destroyForcibly()
                }
            } else {
                try {
                    Files.createSymbolicLink(session, other)
                } catch (e: UnsupportedOperationException) {
                    assumeNoException("Test filesystem lacks symbolic links", e)
                }
            }
            assertTrue(WindowsRecordingStorage.resolveLocalPlayableFiles(recording, paths, prefs).isEmpty())
            assertEquals(0L, WindowsRecordingStorage.localMediaBytes(recording, paths, prefs))
            assertTrue(WindowsRecordingStorage.deleteLocalMediaResult(recording, paths, prefs))
            assertFalse(Files.exists(root))
            assertTrue(Files.isRegularFile(archivePart))
        } finally {
            Files.deleteIfExists(session)
            sandbox.toFile().deleteRecursively()
        }
    }

    @Test
    fun priorDestinationsAreScopedAndMissingMediaRetriesSoonerThanSuccessfulProbes() {
        val tempDir = java.nio.file.Files.createTempDirectory("dialbird-prior-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val prior = File(tempDir, "old-root")
            val selected = File(prior, "rec_selected").apply { mkdirs() }
            File(prior, "rec_other").mkdirs()
            prefs.edit { putString(Recording.PREF_DVR_PRIOR_ROOT_URIS, prior.toURI().toString()) }
            val granted = WindowsRecordingStorage.savedPlaybackRoots(paths, prefs, "rec_selected").map { it.canonicalFile }
            assertTrue(selected.canonicalFile in granted)
            assertFalse(prior.canonicalFile in granted)
            assertFalse(File(prior, "rec_other").canonicalFile in granted)
            val negative = WindowsRecordingStorage.MediaSnapshot(0, true, 0L)
            val positive = WindowsRecordingStorage.MediaSnapshot(1, false, 0L)
            assertFalse(negative.fresh(3_000_000_000L))
            assertTrue(positive.fresh(3_000_000_000L))
            assertFalse(positive.fresh(31_000_000_000L))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deleteLocalMediaNeverDeletesCustomRootOrSiblingsWhenRecordingMovedOut() {
        val tempDir = Files.createTempDirectory("dialbird-storage-containment-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val customRoot = File(tempDir, "CustomDvrRoot").apply { mkdirs() }
            prefs.edit {
                putString(Recording.PREF_DVR_SAF_TREE_URI, customRoot.toURI().toString())
            }

            // Sibling recordings inside customRoot that MUST remain untouched.
            val siblingDir = File(customRoot, "rec_sibling").apply { mkdirs() }
            val siblingFile = File(siblingDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }
            val siblingRootFile = File(customRoot, "sibling_direct.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }

            // Moved recording folder: previously at customRoot/rec_moved, now moved to externalArchive/rec_moved.
            val externalArchive = File(tempDir, "ExternalArchive").apply { mkdirs() }
            val movedDir = File(externalArchive, "rec_moved").apply { mkdirs() }
            val movedPart = File(movedDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }

            // Case 1: safDocumentUri points to the missing per-recording folder inside customRoot.
            val movedDirRec = Recording(
                id = "rec_moved",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News",
                groupKey = "News",
                feedKey = "news",
                title = "Evening News",
                startMs = 1000L,
                endMs = 2000L,
                safDocumentUri = File(customRoot, "rec_moved").toURI().toString(),
            )
            assertFalse(WindowsRecordingStorage.candidateRecordingDirs(movedDirRec, paths, prefs).any {
                it.canonicalPath == customRoot.canonicalPath
            })
            WindowsRecordingStorage.deleteLocalMedia(movedDirRec, paths, prefs)
            assertTrue("Custom root must survive missing folder deletion", customRoot.isDirectory)
            assertTrue("Sibling directory must survive", siblingDir.isDirectory)
            assertTrue("Sibling recording part must survive", siblingFile.isFile)
            assertTrue("Sibling root file must survive", siblingRootFile.isFile)
            assertTrue("Moved recording outside custom root must survive", movedPart.isFile)

            // Case 2: safDocumentUri points to a missing file directly inside customRoot.
            val movedFileRec = movedDirRec.copy(
                id = "rec_moved_file",
                safDocumentUri = File(customRoot, "moved_recording.ts").toURI().toString(),
            )
            assertFalse(WindowsRecordingStorage.candidateRecordingDirs(movedFileRec, paths, prefs).any {
                it.canonicalPath == customRoot.canonicalPath
            })
            WindowsRecordingStorage.deleteLocalMedia(movedFileRec, paths, prefs)
            assertTrue(customRoot.isDirectory)
            assertTrue(siblingFile.isFile)
            assertTrue(siblingRootFile.isFile)

            // Case 3: safDocumentUri erroneously points directly to customRoot or recordingsDir itself.
            val corruptRootRec = movedDirRec.copy(
                id = "rec_corrupt_root",
                safDocumentUri = customRoot.toURI().toString(),
            )
            assertFalse(WindowsRecordingStorage.candidateRecordingDirs(corruptRootRec, paths, prefs).any {
                it.canonicalPath == customRoot.canonicalPath
            })
            WindowsRecordingStorage.deleteLocalMedia(corruptRootRec, paths, prefs)
            assertTrue(customRoot.isDirectory)
            assertTrue(siblingFile.isFile)
            assertTrue(siblingRootFile.isFile)

            // Case 4: Valid per-recording subdirectory IS deleted without touching customRoot or siblings.
            val presentDir = File(customRoot, "rec_present").apply { mkdirs() }
            val presentFile = File(presentDir, "part-000.ts").apply { writeBytes(ByteArray(512) { 0x47 }) }
            val presentRec = movedDirRec.copy(
                id = "rec_present",
                safDocumentUri = presentDir.toURI().toString(),
            )
            WindowsRecordingStorage.deleteLocalMedia(presentRec, paths, prefs)
            assertFalse("Present per-recording folder should be deleted", presentDir.exists())
            assertFalse(presentFile.exists())
            assertTrue("Custom root must still exist", customRoot.isDirectory)
            assertTrue("Sibling recording must still exist", siblingFile.isFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionScheduleIsIdempotentOrReturns409WithoutDisturbingActiveOrScheduledRecording() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-companion-dup-").toFile()
        val clockMs = AtomicLong(2_000_000L)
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
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            val activeId = "active_rec_1"
            val scheduledId = "scheduled_rec_1"
            val activeStart = clockMs.get() - 10_000L
            val activeEnd = clockMs.get() + 300_000L
            val schedStart = clockMs.get() + 600_000L
            val schedEnd = clockMs.get() + 900_000L
            try {
                db.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "win-src-1",
                        name = "Windows M3U",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                        enabled = true,
                    ),
                )
                db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity(
                            channelId = "win-ch-1",
                            sourceId = "win-src-1",
                            streamRef = "http://203.0.113.10/live/espn.ts",
                            canonicalKey = "espn_hd",
                            tvgId = "ESPN.us",
                            tvgIdLower = "espn.us",
                            title = "ESPN HD",
                        ),
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = activeId,
                        channelId = "win-ch-1",
                        sourceId = "win-src-1",
                        channelTitle = "ESPN HD",
                        groupKey = "Sports",
                        feedKey = "espn_hd",
                        title = "Monday Night Game",
                        startMs = activeStart,
                        endMs = activeEnd,
                        status = Recording.ACTIVE,
                        detail = "Recording...",
                        safDocumentUri = paths.dvrRecordingDir(activeId).toURI().toString(),
                        detailCode = RecordingDetailCodes.ACTIVE,
                    ),
                )
                db.recordingDao().upsert(
                    Recording(
                        id = scheduledId,
                        channelId = "win-ch-1",
                        sourceId = "win-src-1",
                        channelTitle = "ESPN HD",
                        groupKey = "Sports",
                        feedKey = "espn_hd",
                        title = "Late Night Sports",
                        startMs = schedStart,
                        endMs = schedEnd,
                        status = Recording.SCHEDULED,
                        detail = "Scheduled",
                        detailCode = RecordingDetailCodes.SCHEDULED,
                    ),
                )
            } finally {
                db.close()
            }

            seedCompanionOwner(paths)
            seedSourceSecrets(paths, "win-src-1", SourceSecrets(playlistUrl = "http://203.0.113.55/list.m3u"))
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

            // 1) Duplicate compatible schedule for ACTIVE slot with different id -> idempotent 200 with activeId.
            val dupActiveId = "apple_dup_active_2"
            val dupActiveJson = """
                {
                  "id":"$dupActiveId",
                  "channelId":"apple-ch-99",
                  "sourceId":"apple-src-99",
                  "channelTitle":"ESPN HD",
                  "feedKey":"espn_hd",
                  "title":"Monday Night Game",
                  "startMs":$activeStart,
                  "endMs":$activeEnd,
                  "streamUrl":"http://203.0.113.55/fallback.ts"
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(dupActiveJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(activeId, obj["id"]!!.jsonPrimitive.content)
                assertEquals(Recording.ACTIVE, obj["status"]!!.jsonPrimitive.content)
            }
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, dupActiveId))

            // 2) Conflicting schedule for ACTIVE slot (shortened endMs) with different id -> 409 Conflict.
            val conflictActiveId = "apple_conflict_active_3"
            val conflictActiveJson = """
                {
                  "id":"$conflictActiveId",
                  "channelId":"win-ch-1",
                  "sourceId":"win-src-1",
                  "channelTitle":"ESPN HD",
                  "feedKey":"espn_hd",
                  "title":"Monday Night Game",
                  "startMs":$activeStart,
                  "endMs":${activeEnd - 60_000L},
                  "streamUrl":"http://203.0.113.55/conflict.ts"
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(conflictActiveJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, conflictActiveId))

            // 3) Duplicate compatible schedule for SCHEDULED slot with different id -> idempotent 200 with scheduledId.
            val dupSchedId = "apple_dup_sched_4"
            val dupSchedJson = """
                {
                  "id":"$dupSchedId",
                  "channelId":"win-ch-1",
                  "sourceId":"win-src-1",
                  "channelTitle":"ESPN HD",
                  "feedKey":"espn_hd",
                  "title":"Late Night Sports",
                  "startMs":$schedStart,
                  "endMs":$schedEnd
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(dupSchedJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val obj = Json.parseToJsonElement(resp.body!!.string()).jsonObject
                assertEquals(scheduledId, obj["id"]!!.jsonPrimitive.content)
                assertEquals(Recording.SCHEDULED, obj["status"]!!.jsonPrimitive.content)
            }

            // 4) Conflicting schedule for SCHEDULED slot (different title) -> 409 Conflict.
            val conflictSchedJson = """
                {
                  "id":"apple_conflict_sched_5",
                  "channelId":"win-ch-1",
                  "sourceId":"win-src-1",
                  "channelTitle":"ESPN HD",
                  "feedKey":"espn_hd",
                  "title":"Completely Different Show",
                  "startMs":$schedStart,
                  "endMs":$schedEnd
                }
            """.trimIndent()
            client.newCall(
                Request.Builder()
                    .url("$base/api/dvr/recordings/schedule")
                    .header("Authorization", "Bearer $bearer")
                    .post(conflictSchedJson.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(409, resp.code)
            }

            // Verify both original rows in Room remain completely intact.
            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val activeRow = verifyDb.recordingDao().find(activeId)
                assertNotNull(activeRow)
                assertEquals(Recording.ACTIVE, activeRow!!.status)
                assertEquals(activeEnd, activeRow.endMs)
                assertNull(verifyDb.recordingDao().find(dupActiveId))
                assertNull(verifyDb.recordingDao().find(conflictActiveId))

                val schedRow = verifyDb.recordingDao().find(scheduledId)
                assertNotNull(schedRow)
                assertEquals(Recording.SCHEDULED, schedRow!!.status)
                assertEquals("Late Night Sports", schedRow.title)
                assertNull(verifyDb.recordingDao().find(dupSchedId))
            } finally {
                verifyDb.close()
            }
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionStreamFallbackEncryptsAtRestRejectsTamperAndDeletesStalePlaintext() {
        val tempDir = Files.createTempDirectory("dialbird-companion-vault-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val recId = "rec_secret_1"
            val secretUrl = "https://user99:superSecretPass42@tv.example.com:8443/live/stream.ts?token=tok_xyz_987"
            val ua = "DialbirdAgent/3.4-SecretUA"

            WindowsRecordingStorage.saveCompanionStreamFallback(paths, recId, secretUrl, ua)

            val companionDir = File(paths.dvrLogsDir, "companion-streams")
            val onDisk = File(companionDir, WindowsRecordingStorage.SHARED_COMPANION_VAULT_FILE_NAME)
            val legacyPerRecording = File(companionDir, "$recId.json")
            assertTrue("Shared vault file should exist", onDisk.isFile)
            assertFalse("New writes must not create per-recording vault files", legacyPerRecording.exists())
            val raw = onDisk.readText(Charsets.UTF_8)
            assertFalse("Plaintext URL must never appear on disk", raw.contains("tv.example.com"))
            assertFalse("Plaintext username must never appear on disk", raw.contains("user99"))
            assertFalse("Plaintext password must never appear on disk", raw.contains("superSecretPass42"))
            assertFalse("Plaintext token must never appear on disk", raw.contains("tok_xyz_987"))
            assertFalse("Plaintext userAgent must never appear on disk", raw.contains(ua))
            assertTrue("Vault envelope must contain ciphertextBase64", raw.contains("\"ciphertextBase64\""))

            val roundTrip = WindowsRecordingStorage.readCompanionStreamFallback(paths, recId)
            assertNotNull(roundTrip)
            assertEquals(secretUrl, roundTrip!!.streamUrl)
            assertEquals(ua, roundTrip.userAgent)

            // Tampering ciphertext must fail closed (return null).
            val key = "\"ciphertextBase64\":\""
            val idx = raw.indexOf(key)
            val endQuote = raw.indexOf('"', idx + key.length)
            assertTrue(idx >= 0 && endQuote > idx + key.length + 16)
            val flipPos = endQuote - 8
            val chars = raw.toCharArray()
            chars[flipPos] = if (chars[flipPos] == 'A') 'B' else 'A'
            onDisk.writeText(String(chars), Charsets.UTF_8)
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, recId))

            // Stale unencrypted legacy JSON on disk must be ignored and deleted.
            onDisk.delete()
            legacyPerRecording.writeText("""{"streamUrl":"http://legacy:secret@192.0.2.5/live.ts","userAgent":"OldUA"}""", Charsets.UTF_8)
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, recId))
            assertFalse("Stale unencrypted legacy .json must be deleted", legacyPerRecording.exists())

            // Encryption failure must fail closed and never write plaintext to disk.
            val failRecId = "rec_fail_closed"
            val failFile = File(companionDir, "$failRecId.json")
            var threw = false
            try {
                WindowsRecordingStorage.saveCompanionStreamFallback(
                    paths = paths,
                    recordingId = failRecId,
                    streamUrl = secretUrl,
                    userAgent = ua,
                    vaultBackend = object : WindowsRecordingStorage.CompanionVaultBackend {
                        override fun write(file: File, key: String, value: String) {
                            throw IllegalStateException("Simulated vault failure")
                        }

                        override fun read(file: File, key: String): String? = null
                    },
                )
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Failed encryption must throw instead of writing plaintext", threw)
            assertFalse("No per-recording file may be left on disk after failed encryption", failFile.exists())
            assertFalse("No shared vault file may be left on disk after failed encryption", onDisk.exists())

            // Multiple recordings share one vault file; deleting one preserves the other.
            val otherRecId = "rec_secret_2"
            WindowsRecordingStorage.saveCompanionStreamFallback(paths, recId, secretUrl, ua)
            WindowsRecordingStorage.saveCompanionStreamFallback(paths, otherRecId, "https://tv.example.com/other.ts", "OtherUA")
            assertTrue(onDisk.isFile)
            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recId)
            assertNull("Deleted recording entry must be removed from shared vault", WindowsRecordingStorage.readCompanionStreamFallback(paths, recId))
            assertEquals(
                "https://tv.example.com/other.ts",
                WindowsRecordingStorage.readCompanionStreamFallback(paths, otherRecId)?.streamUrl,
            )
            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, otherRecId)
            assertNull(WindowsRecordingStorage.readCompanionStreamFallback(paths, otherRecId))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
