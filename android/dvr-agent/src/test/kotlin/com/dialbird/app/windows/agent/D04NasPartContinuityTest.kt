package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Permanent asserting regression suite for D04 (Windows DVR Companion immutable segment IDs,
 * manifestRevision, HTTP 503 on NAS outage with zero index shifting, and non-caching of
 * Unreachable probes) plus daemon D07 retiming & unconditional rating backfill.
 * Converts the `AuditDeepNas` diagnostic fixture into permanent assertions.
 */
class D04NasPartContinuityTest {

    private fun filledTsBytes(sizeBytes: Int, markerByte: Byte): ByteArray =
        ByteArray(sizeBytes) { idx -> if (idx % 188 == 0) 0x47 else markerByte }

    private fun memorySmbSession(data: ByteArray): CompanionSmbReadSession = object : CompanionSmbReadSession {
        override val fileLength: Long = data.size.toLong()
        override fun read(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
            if (offset >= data.size) return -1
            val n = minOf(length, data.size - offset.toInt())
            System.arraycopy(data, offset.toInt(), buffer, dstOffset, n)
            return n
        }
        override fun close() {}
    }

    private fun parseHttpResponse(raw: ByteArray): Triple<Int, Map<String, String>, ByteArray> {
        val sep = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        var splitIdx = -1
        for (i in 0..(raw.size - sep.size)) {
            if (raw[i] == sep[0] && raw[i + 1] == sep[1] && raw[i + 2] == sep[2] && raw[i + 3] == sep[3]) {
                splitIdx = i
                break
            }
        }
        assertTrue("Expected valid HTTP response header delimiter", splitIdx > 0)
        val headerLines = String(raw, 0, splitIdx, Charsets.ISO_8859_1).split("\r\n")
        val statusCode = headerLines.first().split(' ')[1].toInt()
        val headers = headerLines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }.toMap()
        val body = raw.copyOfRange(splitIdx + 4, raw.size)
        return Triple(statusCode, headers, body)
    }

    @Test
    fun d04_leadingNasResolverAndSchedulerPreserveSlotZeroAcrossTransientOutage() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d04-lead-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            val targetId = SmbRecordingStorage.computeTargetId(smbConfig)
            val recId = "rec_d04_lead_1"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val part1 = File(recDir, "part1.ts").apply { writeBytes(filledTsBytes(4096, 0xB1.toByte())) }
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

            // AuditDeepNas phases: Present -> Unreachable (null) -> Present must NEVER shift part1 into slot 0.
            val local = listOf(part1)
            val phases = listOf(Recording.MIN_VALID_TS_BYTES + 4096L, null, Recording.MIN_VALID_TS_BYTES + 4096L)
            for (bytes in phases) {
                val lead = WindowsRecordingStorage.leadingNasPartRelativePath(rec, local, smbConfig) { _, _ -> bytes }
                assertEquals("Slot 0 must stay dialbird/part0.ts when probe=$bytes", "dialbird/part0.ts", lead)
            }
            // Confirmed absent / empty (0L) DOES omit slot 0.
            assertNull(WindowsRecordingStorage.leadingNasPartRelativePath(rec, local, smbConfig) { _, _ -> 0L })

            // Tri-state probeLeadingNasPart distinguishes Present, Unreachable, Absent.
            assertEquals(
                WindowsRecordingStorage.LeadingNasPartResult.Present("dialbird/part0.ts", 4284L),
                WindowsRecordingStorage.probeLeadingNasPart(rec, local, smbConfig) { _, _ -> SmbSizeResult.Found(4284L) },
            )
            assertEquals(
                WindowsRecordingStorage.LeadingNasPartResult.Unreachable("dialbird/part0.ts"),
                WindowsRecordingStorage.probeLeadingNasPart(rec, local, smbConfig) { _, _ -> SmbSizeResult.Unreachable },
            )
            assertEquals(
                WindowsRecordingStorage.LeadingNasPartResult.Absent,
                WindowsRecordingStorage.probeLeadingNasPart(rec, local, smbConfig) { _, _ -> SmbSizeResult.NotFound },
            )

            // WindowsRecordingScheduler.resolvePlaybackUris preserves smb:// at index 0 during Unreachable.
            val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                var probeState: SmbSizeResult = SmbSizeResult.Found(4284L)
                val scheduler = WindowsRecordingScheduler(
                    paths = paths,
                    prefs = prefs,
                    smbSecretStore = InMemorySecretStore().apply { setSmbDvrConfig(smbConfig) },
                    dbProvider = { db },
                    registerWindowsTasks = false,
                    smbSizeResultProbe = { _, _ -> probeState },
                )
                try {
                    val expectedSmbUri = SmbRecordingStorage.buildSmbUriString("dialbird/part0.ts")!!
                    assertEquals(listOf(expectedSmbUri, part1.toURI().toString()), scheduler.resolvePlaybackUris(rec))

                    probeState = SmbSizeResult.Unreachable
                    assertEquals(
                        "Unreachable NAS must still reserve index 0 for smb:// URI",
                        listOf(expectedSmbUri, part1.toURI().toString()),
                        scheduler.resolvePlaybackUris(rec),
                    )

                    probeState = SmbSizeResult.NotFound
                    assertEquals(listOf(part1.toURI().toString()), scheduler.resolvePlaybackUris(rec))
                } finally {
                    scheduler.close()
                }
            } finally {
                db.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun d04_threePartManifestAndStreamingSurviveNasDropWithoutShiftingOrCachingUnreachable() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d04-stream-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore.withLocalKeyFile(DesktopPlatformPaths.detect(tempDir))
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        try {
            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            creds.setSmbDvrConfig(smbConfig)
            val targetId = SmbRecordingStorage.computeTargetId(smbConfig)

            val recId = "rec_d04_3part"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val part0Bytes = filledTsBytes(188 * 16, 0xA0.toByte())
            val part1Bytes = filledTsBytes(188 * 16, 0xB1.toByte())
            val part2Bytes = filledTsBytes(188 * 16, 0xC2.toByte())
            File(recDir, "part1.ts").writeBytes(part1Bytes)
            File(recDir, "part2.ts").writeBytes(part2Bytes)

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News HD",
                groupKey = "news",
                feedKey = "feed-1",
                title = "Three Part Show",
                startMs = 500_000L,
                endMs = 900_000L,
                status = Recording.COMPLETE,
                safDocumentUri = recDir.toURI().toString(),
                smbRelativePath = "dialbird/part0.ts",
                smbTargetId = targetId,
            )
            db.recordingDao().upsert(rec)

            val nasOnline = AtomicBoolean(true)
            val probeCalls = AtomicInteger(0)
            val clockMs = AtomicLong(1_000_000L)
            val sharedCache = ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>()
            val probeFn: (SmbDvrConfig, String) -> SmbSizeResult = { _, _ ->
                probeCalls.incrementAndGet()
                if (nasOnline.get()) SmbSizeResult.Found(part0Bytes.size.toLong()) else SmbSizeResult.Unreachable
            }
            val openFn: (SmbDvrConfig, String) -> CompanionSmbReadSession = { _, _ ->
                if (nasOnline.get()) memorySmbSession(part0Bytes) else throw IOException("NAS share dropped")
            }

            val streamHandler = CompanionStreamHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                json = json,
                allowLoopback = true,
                getDatabase = { db },
                canAccessRecording = { _, _, _, _ -> true },
                nowMsProvider = { clockMs.get() },
                nasLeadCache = sharedCache,
                smbSizeResultProbe = probeFn,
                smbReadSessionOpener = openFn,
            )
            val scheduleHandler = CompanionScheduleHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths),
                json = json,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
                scheduleLock = Any(),
                getDatabase = { db },
                loadPolicy = { error("not used") },
                canAccessRecording = { _, _, _, _ -> true },
                smbSizeResultProbe = probeFn,
                sharedNasLeadCache = sharedCache,
                onRecordingMutated = streamHandler::invalidateNasLeadCache,
            )

            fun getStream(query: Map<String, String>, range: String? = null): Triple<Int, Map<String, String>, ByteArray> {
                val out = ByteArrayOutputStream()
                streamHandler.routeStreamRequest(
                    method = "GET",
                    path = "/api/dvr/recordings/$recId/stream",
                    query = query,
                    headers = if (range != null) mapOf("range" to range) else emptyMap(),
                    output = out,
                )
                return parseHttpResponse(out.toByteArray())
            }

            // ---- Phase 1: NAS online ----
            val dtoOnline = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertEquals(3, dtoOnline.partCount)
            assertTrue(dtoOnline.manifestRevision.isNotBlank())
            assertEquals(listOf("seg_nas_0", "seg_local_part1.ts", "seg_local_part2.ts"), dtoOnline.segments.map { it.segmentId })
            assertEquals(listOf(0, 1, 2), dtoOnline.segments.map { it.partIndex })
            assertEquals(listOf("available", "available", "available"), dtoOnline.segments.map { it.availability })

            // Range read on part=0 and segmentId=seg_nas_0 serve exact part0 bytes.
            val (code0Range, _, body0Range) = getStream(mapOf("part" to "0"), range = "bytes=0-187")
            assertEquals(206, code0Range)
            assertArrayEquals(part0Bytes.copyOfRange(0, 188), body0Range)

            val (codeSeg0, _, bodySeg0) = getStream(mapOf("segmentId" to "seg_nas_0"), range = "bytes=188-375")
            assertEquals(206, codeSeg0)
            assertArrayEquals(part0Bytes.copyOfRange(188, 376), bodySeg0)

            val (code1Online, _, body1Online) = getStream(mapOf("part" to "1"))
            assertEquals(200, code1Online)
            assertArrayEquals(part1Bytes, body1Online)

            val (code2Online, _, body2Online) = getStream(mapOf("segmentId" to "seg_local_part2.ts"))
            assertEquals(200, code2Online)
            assertArrayEquals(part2Bytes, body2Online)

            // ---- Phase 2: Drop NAS share (clock NOT advanced — tests immediate eviction & no 60s Unreachable cache!) ----
            nasOnline.set(false)

            // First request to part=0 fails open, evicts stale Present cache, and returns 503 + Retry-After (NEVER part1!).
            val (code0Dropped, hdrs0Dropped, _) = getStream(mapOf("part" to "0"))
            assertEquals(503, code0Dropped)
            assertTrue("Expected Retry-After header on 503", !hdrs0Dropped["retry-after"].isNullOrBlank())

            // Requesting by segmentId=seg_nas_0 also returns 503 + Retry-After.
            val probesBeforeOutageChecks = probeCalls.get()
            val (codeSeg0Dropped, hdrsSeg0Dropped, _) = getStream(mapOf("segmentId" to "seg_nas_0"))
            assertEquals(503, codeSeg0Dropped)
            assertTrue(!hdrsSeg0Dropped["retry-after"].isNullOrBlank())

            // Manifest during outage keeps partCount=3 and identical segment IDs/indexes while marking seg_nas_0 unavailable.
            val dtoOutage = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertEquals(3, dtoOutage.partCount)
            assertEquals(listOf("seg_nas_0", "seg_local_part1.ts", "seg_local_part2.ts"), dtoOutage.segments.map { it.segmentId })
            assertEquals(listOf(0, 1, 2), dtoOutage.segments.map { it.partIndex })
            assertEquals(listOf("unavailable", "available", "available"), dtoOutage.segments.map { it.availability })
            assertNotEquals("manifestRevision must change when availability changes", dtoOnline.manifestRevision, dtoOutage.manifestRevision)
            assertTrue("Unreachable must NOT be cached across outage probes", probeCalls.get() >= probesBeforeOutageChecks + 2)

            // Critical D04 invariant: part=1 and part=2 STILL serve part1 and part2 with ZERO shifting during outage!
            val (code1Dropped, _, body1Dropped) = getStream(mapOf("part" to "1"))
            assertEquals(200, code1Dropped)
            assertArrayEquals(part1Bytes, body1Dropped)

            val (codeSeg1Dropped, _, bodySeg1Dropped) = getStream(mapOf("segmentId" to "seg_local_part1.ts"))
            assertEquals(200, codeSeg1Dropped)
            assertArrayEquals(part1Bytes, bodySeg1Dropped)

            val (code2Dropped, _, body2Dropped) = getStream(mapOf("part" to "2"))
            assertEquals(200, code2Dropped)
            assertArrayEquals(part2Bytes, body2Dropped)

            // ---- Phase 3: Reconnect NAS (same wall-clock timestamp — must recover IMMEDIATELY!) ----
            nasOnline.set(true)
            val (code0Recovered, _, body0Recovered) = getStream(mapOf("part" to "0"), range = "bytes=0-375")
            assertEquals(206, code0Recovered)
            assertArrayEquals(part0Bytes.copyOfRange(0, 376), body0Recovered)

            val dtoRecovered = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertEquals(3, dtoRecovered.partCount)
            assertEquals(listOf("available", "available", "available"), dtoRecovered.segments.map { it.availability })
            assertEquals(dtoOnline.manifestRevision, dtoRecovered.manifestRevision)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun d07_daemonEvaluatorRetimesExistingRuleBookingAndBackfillsRatingsWithoutRules() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d07-daemon-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val nowMs = 1_800_000_000_000L
            val nowSec = nowMs / 1000L
            val startSec = nowSec + 7_200L
            val endSec = startSec + 3_600L

            db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Owner"))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test Source",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity(
                        channelId = "ch-1",
                        sourceId = "src-1",
                        streamRef = "http://example.invalid/1.ts",
                        title = "News 1",
                        tvgIdLower = "news.tv",
                    ),
                ),
            )

            // 1. Even with ZERO Auto-DVR rules, DaemonAutoDvrEvaluator backfills blank ratings on scheduled recordings.
            val manualRec = Recording(
                id = "rec_manual_1",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News 1",
                groupKey = "News",
                feedKey = "news",
                title = "Evening News",
                startMs = startSec * 1000L,
                endMs = endSec * 1000L,
                status = Recording.SCHEDULED,
                contentRating = "",
            )
            db.recordingDao().upsert(manualRec)
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "news.tv",
                        startEpochSec = startSec,
                        endEpochSec = endSec,
                        title = "Evening News",
                        contentRating = "TV-14",
                    ),
                ),
            )
            val evaluator = DaemonAutoDvrEvaluator(
                paths = paths,
                prefs = prefs,
                db = db,
                scheduleFn = { _, _, _, _ -> },
                nowMs = { nowMs },
            )
            assertNull("No rules -> evaluateOnce returns null after rating backfill", evaluator.evaluateOnce())
            assertEquals("TV-14", db.recordingDao().find("rec_manual_1")?.contentRating)

            // 2. With a rule-owned booking, shifted guide updates Room window via updateScheduledWindow without duplicating.
            db.recordingDao().deleteIdle("rec_manual_1")
            db.autoDvrRuleDao().upsert(
                AutoDvrRuleEntity(
                    id = "rule-news",
                    label = "Evening News",
                    ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                    matchQuery = "Evening News",
                    channelId = "ch-1",
                    enabled = true,
                ),
            )
            db.recordingDao().upsert(
                manualRec.copy(
                    id = "rec_rule_1",
                    autoRuleId = "rule-news",
                    programUid = "uid_news_1",
                ),
            )
            db.epgProgramDao().deleteBySource("src-1")
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "news.tv",
                        startEpochSec = startSec + 900L,
                        endEpochSec = endSec + 900L,
                        title = "Evening News Extended",
                        catchupId = "uid_news_1",
                        contentRating = "TV-PG",
                    ),
                ),
            )
            val scheduledNew = ArrayList<Recording>()
            val retimingEvaluator = DaemonAutoDvrEvaluator(
                paths = paths,
                prefs = prefs,
                db = db,
                scheduleFn = { item, _, _, _ -> scheduledNew.add(item) },
                nowMs = { nowMs },
            )
            val eval1 = retimingEvaluator.evaluateOnce()
            assertEquals(1, eval1?.retimedCount)
            assertEquals(0, eval1?.scheduledCount)
            assertTrue(scheduledNew.isEmpty())
            val retimedRow = db.recordingDao().find("rec_rule_1")!!
            assertEquals((startSec + 900L) * 1000L, retimedRow.startMs)
            assertEquals((endSec + 900L) * 1000L, retimedRow.endMs)
            assertEquals("Evening News Extended", retimedRow.title)

            // Second evaluation is idempotent (0 retimes, 0 new bookings).
            val eval2 = retimingEvaluator.evaluateOnce()
            assertEquals(0, eval2?.retimedCount)
            assertEquals(0, eval2?.scheduledCount)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    /**
     * Permanent asserting conversion of `RecheckNas.kt` (D04 Round 2):
     * Confirmed NAS deletion (`SmbSizeResult.NotFound`) or a share change MUST NEVER renumber
     * local `part1.ts` into legacy `?part=0` or `part2.ts` into `?part=1`.
     */
    @Test
    fun d04_confirmedNasAbsenceAndShareChangePreserveSlotIndicesAndRejectLegacyPartZero() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d04-recheck-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore.withLocalKeyFile(DesktopPlatformPaths.detect(tempDir))
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        try {
            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            creds.setSmbDvrConfig(smbConfig)
            val targetId = SmbRecordingStorage.computeTargetId(smbConfig)

            val recId = "rec_d04_recheck_3part"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val part0Bytes = filledTsBytes(188 * 16, 0xA0.toByte())
            val part1Bytes = filledTsBytes(188 * 16, 0xB1.toByte())
            val part2Bytes = filledTsBytes(188 * 16, 0xC2.toByte())
            File(recDir, "part1.ts").writeBytes(part1Bytes)
            File(recDir, "part2.ts").writeBytes(part2Bytes)

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News HD",
                groupKey = "news",
                feedKey = "feed-1",
                title = "Three Part Show",
                startMs = 500_000L,
                endMs = 900_000L,
                status = Recording.COMPLETE,
                safDocumentUri = recDir.toURI().toString(),
                smbRelativePath = "dialbird/part0.ts",
                smbTargetId = targetId,
            )
            db.recordingDao().upsert(rec)

            val nasPresent = AtomicBoolean(true)
            val probeCalls = AtomicInteger(0)
            val clockMs = AtomicLong(1_000_000L)
            val sharedCache = ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>()
            val probeFn: (SmbDvrConfig, String) -> SmbSizeResult = { _, _ ->
                probeCalls.incrementAndGet()
                if (nasPresent.get()) SmbSizeResult.Found(part0Bytes.size.toLong()) else SmbSizeResult.NotFound
            }
            val openFn: (SmbDvrConfig, String) -> CompanionSmbReadSession = { _, _ ->
                if (nasPresent.get()) memorySmbSession(part0Bytes) else throw IOException("NAS file deleted")
            }

            val streamHandler = CompanionStreamHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                json = json,
                allowLoopback = true,
                getDatabase = { db },
                canAccessRecording = { _, _, _, _ -> true },
                nowMsProvider = { clockMs.get() },
                nasLeadCache = sharedCache,
                smbSizeResultProbe = probeFn,
                smbReadSessionOpener = openFn,
            )
            val scheduleHandler = CompanionScheduleHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths),
                json = json,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { clockMs.get() },
                scheduleLock = Any(),
                getDatabase = { db },
                loadPolicy = { error("not used") },
                canAccessRecording = { _, _, _, _ -> true },
                smbSizeResultProbe = probeFn,
                sharedNasLeadCache = sharedCache,
                onRecordingMutated = streamHandler::invalidateNasLeadCache,
            )

            fun getStream(query: Map<String, String>, range: String? = null): Triple<Int, Map<String, String>, ByteArray> {
                val out = ByteArrayOutputStream()
                streamHandler.routeStreamRequest(
                    method = "GET",
                    path = "/api/dvr/recordings/$recId/stream",
                    query = query,
                    headers = if (range != null) mapOf("range" to range) else emptyMap(),
                    output = out,
                )
                return parseHttpResponse(out.toByteArray())
            }

            // Phase 1: NAS online -> 3 stable slots (0=NAS, 1=part1, 2=part2).
            val dtoOnline = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertEquals(3, dtoOnline.partCount)
            assertEquals(listOf("seg_nas_0", "seg_local_part1.ts", "seg_local_part2.ts"), dtoOnline.segments.map { it.segmentId })
            assertEquals(listOf(0, 1, 2), dtoOnline.segments.map { it.partIndex })
            assertEquals(listOf("available", "available", "available"), dtoOnline.segments.map { it.availability })

            val (code0Online, _, body0Online) = getStream(mapOf("part" to "0"), range = "bytes=0-187")
            assertEquals(206, code0Online)
            assertArrayEquals(part0Bytes.copyOfRange(0, 188), body0Online)

            // Phase 2: Confirmed NAS deletion (`NotFound`) + advance clock past cache TTL.
            nasPresent.set(false)
            clockMs.addAndGet(3_600_000L)
            val dtoAbsent = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertTrue("Expected fresh probe after TTL expiry", probeCalls.get() > 1)
            assertEquals("Confirmed NAS absence must preserve partCount=3 tombstone", 3, dtoAbsent.partCount)
            assertEquals(listOf("seg_nas_0", "seg_local_part1.ts", "seg_local_part2.ts"), dtoAbsent.segments.map { it.segmentId })
            assertEquals(listOf(0, 1, 2), dtoAbsent.segments.map { it.partIndex })
            assertEquals(listOf("absent", "available", "available"), dtoAbsent.segments.map { it.availability })
            assertNotEquals("manifestRevision must advance on confirmed NAS absence", dtoOnline.manifestRevision, dtoAbsent.manifestRevision)

            // Legacy ?part=0 and segment=seg_nas_0 MUST return 404 (NEVER serve part1Bytes!).
            val (codePart0Absent, _, bodyPart0Absent) = getStream(mapOf("part" to "0"), range = "bytes=0-187")
            assertEquals("Previously issued ?part=0 must fail with 404 when NAS lead is absent", 404, codePart0Absent)
            assertTrue("?part=0 must never return part1_local bytes", !bodyPart0Absent.contentEquals(part1Bytes.copyOfRange(0, 188)))

            val (codeSeg0Absent, _, _) = getStream(mapOf("segment" to "seg_nas_0"), range = "bytes=0-187")
            assertEquals(404, codeSeg0Absent)
            val (codeSegId0Absent, _, _) = getStream(mapOf("segmentId" to "seg_nas_0"), range = "bytes=0-187")
            assertEquals(404, codeSegId0Absent)

            // Local parts retain their original slot indices 1 and 2 (part=1 serves part1, NOT part2!).
            val (codePart1Absent, _, bodyPart1Absent) = getStream(mapOf("part" to "1"), range = "bytes=0-187")
            assertEquals(206, codePart1Absent)
            assertArrayEquals(part1Bytes.copyOfRange(0, 188), bodyPart1Absent)

            val (codeSeg1Absent, _, bodySeg1Absent) = getStream(mapOf("segment" to "seg_local_part1.ts"))
            assertEquals(200, codeSeg1Absent)
            assertArrayEquals(part1Bytes, bodySeg1Absent)

            val (codePart2Absent, _, bodyPart2Absent) = getStream(mapOf("part" to "2"))
            assertEquals(200, codePart2Absent)
            assertArrayEquals(part2Bytes, bodyPart2Absent)

            // Stale manifestRevision on legacy numeric ?part=1 is rejected with 409 Conflict.
            val (codeStaleRev, _, _) = getStream(mapOf("part" to "1", "rev" to dtoOnline.manifestRevision))
            assertEquals(409, codeStaleRev)

            // Phase 3: Swapped SMB share with same relative filename reports "unavailable" in manifest (NOT "absent")
            // and fails explicitly (409) without shifting local slots.
            nasPresent.set(true)
            val differentShare = smbConfig.copy(host = "192.168.0.50", share = "other_dvr")
            creds.setSmbDvrConfig(differentShare)
            clockMs.addAndGet(3_600_000L)

            val dtoSwapped = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = differentShare)
            assertEquals("unavailable", dtoSwapped.segments.first().availability)
            assertEquals("seg_nas_0", dtoSwapped.segments.first().segmentId)

            val unconfiguredSmb = smbConfig.copy(enabled = false)
            val dtoUnconfigured = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = unconfiguredSmb)
            assertEquals("unavailable", dtoUnconfigured.segments.first().availability)

            val (codeSwapped0, _, _) = getStream(mapOf("part" to "0"))
            assertEquals(409, codeSwapped0)
            val (codeSwappedSeg0, _, _) = getStream(mapOf("segment" to "seg_nas_0"))
            assertEquals(409, codeSwappedSeg0)
            val (codeSwapped1, _, bodySwapped1) = getStream(mapOf("part" to "1"))
            assertEquals(200, codeSwapped1)
            assertArrayEquals(part1Bytes, bodySwapped1)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun d04_segmentAddressedHlsPlaylistCarriesSegmentAndManifestRevisionToChildRoutes() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-d04-hls-seg-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore.withLocalKeyFile(DesktopPlatformPaths.detect(tempDir))
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        try {
            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = "192.168.1.50",
                share = "dvr",
                subdir = "dialbird",
                username = "guest",
                password = "",
            )
            creds.setSmbDvrConfig(smbConfig)
            val targetId = SmbRecordingStorage.computeTargetId(smbConfig)

            val recId = "rec_d04_hls_part"
            val recDir = paths.dvrRecordingDir(recId).apply { mkdirs() }
            val variantsDir = File(recDir, "variants").apply { mkdirs() }
            val segBytes = filledTsBytes(188 * 4, 0xD3.toByte())
            File(variantsDir, "seg_0001.ts").writeBytes(segBytes)
            File(variantsDir, "720p.m3u8").writeText(
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:6.0,\nseg_0001.ts\n#EXT-X-ENDLIST\n",
            )
            File(recDir, "index.m3u8").writeText(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1500000\nvariants/720p.m3u8\n",
            )

            val rec = Recording(
                id = recId,
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News HD",
                groupKey = "news",
                feedKey = "feed-1",
                title = "HLS Continuation Show",
                startMs = 500_000L,
                endMs = 900_000L,
                status = Recording.COMPLETE,
                safDocumentUri = recDir.toURI().toString(),
                smbRelativePath = "dialbird/part0.ts",
                smbTargetId = targetId,
            )
            db.recordingDao().upsert(rec)

            val sharedCache = ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>()
            val probeAbsent: (SmbDvrConfig, String) -> SmbSizeResult = { _, _ -> SmbSizeResult.NotFound }
            val streamHandler = CompanionStreamHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                json = json,
                allowLoopback = true,
                getDatabase = { db },
                canAccessRecording = { _, _, _, _ -> true },
                nasLeadCache = sharedCache,
                smbSizeResultProbe = probeAbsent,
            )
            val scheduleHandler = CompanionScheduleHandler(
                paths = paths,
                prefs = prefs,
                creds = creds,
                scheduler = DesktopDvrSchedulers.forCurrentOs(paths),
                json = json,
                allowLoopback = true,
                scheduleWindowsTasks = false,
                nowMsProvider = { 1_000_000L },
                scheduleLock = Any(),
                getDatabase = { db },
                loadPolicy = { error("not used") },
                canAccessRecording = { _, _, _, _ -> true },
                smbSizeResultProbe = probeAbsent,
                sharedNasLeadCache = sharedCache,
                onRecordingMutated = streamHandler::invalidateNasLeadCache,
            )

            val dto = scheduleHandler.toCompanionDto(rec, precomputedSmbConfig = smbConfig)
            assertEquals(2, dto.partCount)
            assertEquals(listOf("seg_nas_0", "seg_local_index.m3u8"), dto.segments.map { it.segmentId })
            assertEquals(listOf(0, 1), dto.segments.map { it.partIndex })
            assertEquals(listOf("absent", "available"), dto.segments.map { it.availability })
            val rev = dto.manifestRevision
            assertTrue(rev.isNotBlank())

            val masterOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to rev),
                headers = emptyMap(),
                output = masterOut,
            )
            val (masterCode, _, masterBody) = parseHttpResponse(masterOut.toByteArray())
            assertEquals(200, masterCode)
            val masterText = String(masterBody, Charsets.UTF_8)
            assertTrue(
                "Expected child variant URL to include segment & rev: $masterText",
                "/api/dvr/recordings/$recId/stream/variants/720p.m3u8?segment=seg_local_index.m3u8&rev=$rev" in masterText,
            )

            val variantOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/variants/720p.m3u8",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to rev),
                headers = emptyMap(),
                output = variantOut,
            )
            val (variantCode, _, variantBody) = parseHttpResponse(variantOut.toByteArray())
            assertEquals(200, variantCode)
            val variantText = String(variantBody, Charsets.UTF_8)
            assertTrue(
                "Expected child TS URL to include segment & rev: $variantText",
                "/api/dvr/recordings/$recId/stream/variants/seg_0001.ts?segment=seg_local_index.m3u8&rev=$rev" in variantText,
            )

            val tsOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/variants/seg_0001.ts",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to rev),
                headers = emptyMap(),
                output = tsOut,
            )
            val (tsCode, _, tsBody) = parseHttpResponse(tsOut.toByteArray())
            assertEquals(200, tsCode)
            assertArrayEquals(segBytes, tsBody)

            // Part 0 must remain 404 (absent NAS tombstone), NEVER serving index.m3u8.
            val part0Out = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream",
                query = mapOf("part" to "0"),
                headers = emptyMap(),
                output = part0Out,
            )
            val (part0Code, _, _) = parseHttpResponse(part0Out.toByteArray())
            assertEquals(404, part0Code)

            // HEAD request for segment 0 returns 404 with empty body; HEAD for local segment returns 200 with empty body.
            val headAbsentOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "HEAD",
                path = "/api/dvr/recordings/$recId/stream",
                query = mapOf("segment" to "seg_nas_0", "rev" to rev),
                headers = emptyMap(),
                output = headAbsentOut,
            )
            val (headAbsentCode, _, headAbsentBody) = parseHttpResponse(headAbsentOut.toByteArray())
            assertEquals(404, headAbsentCode)
            assertTrue(headAbsentBody.isEmpty() || headAbsentBody.decodeToString().contains("error"))

            val headLocalOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "HEAD",
                path = "/api/dvr/recordings/$recId/stream",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to rev),
                headers = emptyMap(),
                output = headLocalOut,
            )
            val (headLocalCode, _, headLocalBody) = parseHttpResponse(headLocalOut.toByteArray())
            assertEquals(200, headLocalCode)
            assertEquals(0, headLocalBody.size)

            // Stale manifestRevision MUST return 409 Conflict even when ?segment= is specified (B-M19).
            val staleSegOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to "0000000000000000"),
                headers = emptyMap(),
                output = staleSegOut,
            )
            val (staleSegCode, _, _) = parseHttpResponse(staleSegOut.toByteArray())
            assertEquals(409, staleSegCode)

            val staleChildOut = ByteArrayOutputStream()
            streamHandler.routeStreamRequest(
                method = "GET",
                path = "/api/dvr/recordings/$recId/stream/variants/720p.m3u8",
                query = mapOf("segment" to "seg_local_index.m3u8", "rev" to "0000000000000000"),
                headers = emptyMap(),
                output = staleChildOut,
            )
            val (staleChildCode, _, _) = parseHttpResponse(staleChildOut.toByteArray())
            assertEquals(409, staleChildCode)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
