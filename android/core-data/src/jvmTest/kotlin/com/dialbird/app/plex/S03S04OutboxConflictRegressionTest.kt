package com.dialbird.app.plex

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent regression suite for S03 (operation-scoped outbox error classification, TIMELINE_SENT
 * two-step split, retry cap -> BLOCKED, and revision guard) and S04 (3-way conflict resolution for
 * undated, equal-second, baseline-matched, remote-reset, and explicit-restart progress rows).
 * Adapted from diagnostic fixtures AuditDeepWrite and AuditDeepOutbox.
 */
class S03S04OutboxConflictRegressionTest {

    private val base = "https://fixture.example.invalid"
    private val config = PlexConfig(
        enabled = true,
        serverMachineId = "B",
        accountToken = "srv-tok",
        serverAccessToken = "srv-tok",
        ownerUserUuid = "owner",
        activeHomeUserUuid = "owner",
        clientIdentifier = "fixture",
        wanBaseUrls = listOf(base),
    )

    private fun pending(
        key: String,
        timestamp: Long,
        positionMs: Long = 420_000L,
        durationMs: Long = 6_900_000L,
        markedWatched: Boolean = false,
        actionType: String = PlexOfflineProgressOutboxEntity.ACTION_PROGRESS,
        baselineKnown: Boolean = false,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
    ) = PlexOfflineProgressOutboxEntity(
        plexUserUuid = "owner",
        serverMachineId = "B",
        ratingKey = key,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        updatedAtEpochMs = timestamp,
        actionType = actionType,
        baselineKnown = baselineKnown,
        baselineWatched = baselineWatched,
        baselinePositionMs = baselinePositionMs,
        baselineLastPlayedMs = baselineLastPlayedMs,
    )

    @Test
    fun s03_rejectedProgressWriteStaysActionableAndSucceedsOnRecovery() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requests = CopyOnWriteArrayList<Request>()
        var timelineStatus = 404
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            val status = if (req.url.encodedPath == "/:/timeline") timelineStatus else 200
            val body = """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"film","title":"A film","viewCount":0,"viewOffset":1000,"lastViewedAt":19}]}}"""
            Response.Builder().request(req).code(status).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        val outbox = db.plexOfflineProgressOutboxDao()
        try {
            outbox.upsert(pending("film", 20_999L))

            // 404 on /:/timeline MUST NOT mark the row synced!
            val flushedOn404 = PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 40_000L })
            assertEquals(0, flushedOn404)
            val after404 = assertNotNull(outbox.getByKey("default", "owner", "B", "film"))
            assertNull(after404.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, after404.syncState)
            assertEquals(PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS, after404.failedOperation)
            assertEquals(404, after404.lastHttpStatus)
            assertEquals(1, after404.retryCount)
            assertEquals(1, outbox.getPending().size)
            assertEquals(listOf("/library/metadata/film", "/:/timeline"), requests.map { it.url.encodedPath })

            // 410 on /:/timeline also keeps the row actionable (increments retryCount to 2).
            timelineStatus = 410
            requests.clear()
            assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 41_000L }))
            val after410 = assertNotNull(outbox.getByKey("default", "owner", "B", "film"))
            assertNull(after410.syncedAtEpochMs)
            assertEquals(410, after410.lastHttpStatus)
            assertEquals(2, after410.retryCount)

            // Transient 401/429/500 keep row actionable without burning retryCount.
            for (transientCode in listOf(401, 429, 500)) {
                timelineStatus = transientCode
                assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 42_000L }))
                val row = assertNotNull(outbox.getByKey("default", "owner", "B", "film"))
                assertNull(row.syncedAtEpochMs)
                assertEquals(2, row.retryCount, "HTTP $transientCode must not burn retry budget")
                assertEquals(transientCode, row.lastHttpStatus)
            }

            // Once the server recovers to HTTP 200, the pending progress write delivers cleanly.
            timelineStatus = 200
            requests.clear()
            val flushedOn200 = PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 45_000L })
            assertEquals(1, flushedOn200)
            val after200 = assertNotNull(outbox.getByKey("default", "owner", "B", "film"))
            assertEquals(45_000L, after200.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, after200.syncState)
            assertEquals("", after200.failedOperation)
            assertEquals(0, after200.lastHttpStatus)
            assertTrue(outbox.getPending().isEmpty())
            assertEquals(listOf("/library/metadata/film", "/:/timeline"), requests.map { it.url.encodedPath })
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun s03_metadata404And410RetireWhileTwoStepScrobbleFailurePreservesTimelineSentAndRetryCapBlocks() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val paths = CopyOnWriteArrayList<String>()
        var scrobbleStatus = 404
        var failWithTransport = false
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            paths.add(req.url.encodedPath)
            if (failWithTransport) throw IOException("Network dropped")
            val (code, body) = when (req.url.encodedPath) {
                "/library/metadata/gone404" -> 404 to "{}"
                "/library/metadata/gone410" -> 410 to "{}"
                "/library/metadata/watchedItem" -> 200 to """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"watchedItem","title":"Film","viewCount":0,"viewOffset":0,"lastViewedAt":10}]}}"""
                "/library/metadata/always404write" -> 200 to """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"always404write","title":"Film","viewCount":0,"viewOffset":0,"lastViewedAt":10}]}}"""
                "/:/timeline" -> {
                    val key = req.url.queryParameter("ratingKey")
                    if (key == "always404write") 404 to "{}" else 200 to "{}"
                }
                "/:/scrobble" -> scrobbleStatus to "{}"
                else -> 200 to "{}"
            }
            Response.Builder().request(req).code(code).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        val outbox = db.plexOfflineProgressOutboxDao()
        try {
            // 1) Metadata 404 and 410 retire missing items without calling /:/timeline.
            outbox.upsert(pending("gone404", 20_000L))
            outbox.upsert(pending("gone410", 20_001L))
            PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 30_000L })
            assertNotNull(outbox.getByKey("default", "owner", "B", "gone404")?.syncedAtEpochMs)
            assertNotNull(outbox.getByKey("default", "owner", "B", "gone410")?.syncedAtEpochMs)
            assertTrue(paths.none { it == "/:/timeline" })

            // 2) Two-step watched replay: timeline 200 + scrobble 404 commits TIMELINE_SENT so retry ONLY scrobbles!
            paths.clear()
            outbox.upsert(pending("watchedItem", 25_000L, positionMs = 6_500_000L, markedWatched = true))
            assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 31_000L }))
            val midState = assertNotNull(outbox.getByKey("default", "owner", "B", "watchedItem"))
            assertNull(midState.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT, midState.syncState)
            assertEquals(31_000L, midState.timelineSyncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED, midState.failedOperation)
            assertEquals(404, midState.lastHttpStatus)
            assertEquals(listOf("/library/metadata/watchedItem", "/:/timeline", "/:/scrobble"), paths)

            // Transport error on retry preserves TIMELINE_SENT without burning retryCount.
            paths.clear()
            failWithTransport = true
            assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 32_000L }))
            val afterTransport = assertNotNull(outbox.getByKey("default", "owner", "B", "watchedItem"))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT, afterTransport.syncState)
            assertEquals(1, afterTransport.retryCount)
            assertEquals(listOf("/:/scrobble"), paths)

            // Scrobble recovers -> sends ONLY /:/scrobble (zero duplicate /:/timeline!) and marks SYNCED.
            paths.clear()
            failWithTransport = false
            scrobbleStatus = 200
            assertEquals(1, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 33_000L }))
            assertEquals(listOf("/:/scrobble"), paths)
            val completed = assertNotNull(outbox.getByKey("default", "owner", "B", "watchedItem"))
            assertEquals(33_000L, completed.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, completed.syncState)

            // 3) Exhausting MAX_RETRY_ATTEMPTS on write 404 transitions to BLOCKED (visible & manually retryable).
            outbox.upsert(pending("always404write", 26_000L))
            repeat(PlexOfflineOutboxSyncer.MAX_RETRY_ATTEMPTS) {
                PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 35_000L + it })
            }
            val blocked = assertNotNull(outbox.getByKey("default", "owner", "B", "always404write"))
            assertNull(blocked.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED, blocked.syncState)
            assertEquals(PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS, blocked.failedOperation)
            assertEquals(404, blocked.lastHttpStatus)
            assertTrue(outbox.getPending().isEmpty())
            assertEquals(listOf("always404write"), PlexOfflineOutboxSyncer.getBlocked(db, "B").map { it.ratingKey })
            assertTrue(outbox.hasPendingForDownload("default", "owner", "B", "always404write"))

            // Manual retryBlocked moves it back to PENDING with retryCount reset.
            assertTrue(PlexOfflineOutboxSyncer.retryBlocked(db, blocked, nowMs = 50_000L))
            val requeued = assertNotNull(outbox.getByKey("default", "owner", "B", "always404write"))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, requeued.syncState)
            assertEquals(0, requeued.retryCount)
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun s03_revisionGuardProtectsNewerLocalProgressArrivingDuringInFlightFlush() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val outbox = db.plexOfflineProgressOutboxDao()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/:/timeline") {
                // Simulate newer local playback writing a higher revision while the older write is in flight.
                runBlocking {
                    outbox.upsertIfNewer(pending("race", 25_000L, positionMs = 900_000L))
                }
                return@addInterceptor Response.Builder().request(req).code(404).message("Not Found")
                    .protocol(Protocol.HTTP_1_1).body("{}".toResponseBody()).build()
            }
            val body = """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"race","title":"Race","viewCount":0,"viewOffset":0,"lastViewedAt":10}]}}"""
            Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        try {
            outbox.upsert(pending("race", 20_000L, positionMs = 400_000L))
            PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 30_000L })

            val latest = assertNotNull(outbox.getByKey("default", "owner", "B", "race"))
            assertEquals(25_000L, latest.updatedAtEpochMs)
            assertEquals(900_000L, latest.positionMs)
            assertNull(latest.syncedAtEpochMs)
            assertEquals(0, latest.retryCount, "Stale 404 failure must not pollute newer revision")
            assertEquals("", latest.failedOperation)
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun s04_ambiguousUndatedAndEqualSecondConflictsAreRetainedAndExplicitlyResolvable() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requests = CopyOnWriteArrayList<Request>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            val body = when (req.url.encodedPath) {
                "/library/metadata/undated" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"undated","title":"Film","viewCount":0,"viewOffset":2520000}]}}"""
                "/library/metadata/tie" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"tie","title":"Film","viewCount":0,"viewOffset":2520000,"lastViewedAt":20}]}}"""
                "/library/metadata/older" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"older","title":"Film","viewCount":0,"viewOffset":2520000,"lastViewedAt":19}]}}"""
                "/library/metadata/newer" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"newer","title":"Film","viewCount":0,"viewOffset":2520000,"lastViewedAt":21}]}}"""
                "/library/metadata/baselineMatch" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"baselineMatch","title":"Film","viewCount":0,"viewOffset":2520000}]}}"""
                "/library/metadata/remoteReset" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"remoteReset","title":"Film","viewCount":0,"viewOffset":0}]}}"""
                "/library/metadata/restartWatched" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"restartWatched","title":"Film","viewCount":1,"viewOffset":0}]}}"""
                "/library/metadata/forwardSeek" -> """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"forwardSeek","title":"Film","viewCount":0,"viewOffset":1200000}]}}"""
                else -> """{"MediaContainer":{"size":0,"Metadata":[]}}"""
            }
            Response.Builder().request(req).code(200).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        val outbox = db.plexOfflineProgressOutboxDao()
        try {
            // 1) AuditDeepOutbox core triad: undated -> CONFLICT, equal-second tie -> CONFLICT, older -> LOCAL_WINS.
            for (k in listOf("undated", "tie", "older", "newer")) {
                outbox.upsert(pending(k, 20_999L, positionMs = 420_000L))
            }
            // 2) Baseline match on explicit restart (42m baseline == 42m undated server) -> LOCAL_WINS!
            outbox.upsert(
                pending(
                    key = "baselineMatch",
                    timestamp = 20_999L,
                    positionMs = 420_000L,
                    actionType = PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART,
                    baselineKnown = true,
                    baselineWatched = false,
                    baselinePositionMs = 2_520_000L,
                    baselineLastPlayedMs = 0L,
                ),
            )
            // 3) Remote reset while offline (baseline was 42m, undated remote reset to 0m) -> CONFLICT!
            outbox.upsert(
                pending(
                    key = "remoteReset",
                    timestamp = 20_999L,
                    positionMs = 2_700_000L,
                    baselineKnown = true,
                    baselineWatched = false,
                    baselinePositionMs = 2_520_000L,
                    baselineLastPlayedMs = 0L,
                ),
            )
            // 4) Explicit restart without baseline against undated watched server -> CONFLICT!
            outbox.upsert(
                pending(
                    key = "restartWatched",
                    timestamp = 20_999L,
                    positionMs = 420_000L,
                    actionType = PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART,
                ),
            )
            // 5) Normal forward seek (local 50m > server 20m undated) -> LOCAL_WINS!
            outbox.upsert(pending("forwardSeek", 20_999L, positionMs = 3_000_000L))

            PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 40_000L })

            val timelineKeys = requests.filter { it.url.encodedPath == "/:/timeline" }
                .mapNotNull { it.url.queryParameter("ratingKey") }
                .toSet()
            assertEquals(setOf("older", "baselineMatch", "forwardSeek"), timelineKeys)

            // Verify SYNCED outcomes.
            for (syncedKey in listOf("older", "newer", "baselineMatch", "forwardSeek")) {
                val row = assertNotNull(outbox.getByKey("default", "owner", "B", syncedKey))
                assertEquals(40_000L, row.syncedAtEpochMs, syncedKey)
                assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, row.syncState, syncedKey)
            }

            // Verify CONFLICT outcomes retain remote snapshot and are never marked synced.
            val conflicts = PlexOfflineOutboxSyncer.getConflicts(db, "B").associateBy { it.ratingKey }
            assertEquals(setOf("undated", "tie", "remoteReset", "restartWatched"), conflicts.keys)
            val undatedRow = assertNotNull(conflicts["undated"])
            assertNull(undatedRow.syncedAtEpochMs)
            assertEquals(2_520_000L, undatedRow.conflictRemotePositionMs)
            assertEquals(0L, undatedRow.conflictRemoteLastPlayedMs)
            assertTrue(outbox.hasPendingForDownload("default", "owner", "B", "undated"))

            val tieRow = assertNotNull(conflicts["tie"])
            assertNull(tieRow.syncedAtEpochMs)
            assertEquals(2_520_000L, tieRow.conflictRemotePositionMs)
            assertEquals(20_000L, tieRow.conflictRemoteLastPlayedMs)

            // Explicit user choice: resolve "undated" in favor of LOCAL -> re-baselines & sends timeline on next flush!
            requests.clear()
            assertTrue(PlexOfflineOutboxSyncer.resolveConflictUseLocal(db, undatedRow, nowMs = 50_000L))
            val resolvedLocalFlush = PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 51_000L })
            assertEquals(1, resolvedLocalFlush)
            assertEquals(1, requests.count { it.url.encodedPath == "/:/timeline" && it.url.queryParameter("ratingKey") == "undated" })
            assertEquals(51_000L, outbox.getByKey("default", "owner", "B", "undated")?.syncedAtEpochMs)

            // Explicit user choice: resolve "tie" in favor of SERVER -> marks SYNCED with zero server writes!
            requests.clear()
            assertTrue(PlexOfflineOutboxSyncer.resolveConflictUseServer(db, tieRow, nowMs = 52_000L))
            val resolvedTie = assertNotNull(outbox.getByKey("default", "owner", "B", "tie"))
            assertEquals(52_000L, resolvedTie.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, resolvedTie.syncState)
            assertFalse(outbox.hasPendingForDownload("default", "owner", "B", "tie"))
            assertTrue(requests.isEmpty())
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun s03_retryBlockedPreservesUserEventClockYieldsServerWinsAgainstNewerRemoteAndRestoresTimelineSent() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckRetryClock.retryAfterNewerRemotePlayback.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requests = CopyOnWriteArrayList<Request>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            val body = when (req.url.encodedPath) {
                "/library/metadata/film" ->
                    """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"film","title":"Film","viewCount":0,"viewOffset":900000,"lastViewedAt":20}]}}"""
                else -> "{}"
            }
            Response.Builder().request(req).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val blocked = PlexOfflineProgressOutboxEntity(
                profileId = "p",
                plexUserUuid = "owner",
                serverMachineId = "B",
                ratingKey = "film",
                positionMs = 60_000L,
                durationMs = 5_000_000L,
                updatedAtEpochMs = 10_000L,
                syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
                failedOperation = PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS,
                lastHttpStatus = 404,
            )
            dao.upsert(blocked)
            val server = PlexOfflineOutboxSyncer.RemoteProgressSnapshot(
                watched = false,
                lastPlayedMs = 20_000L,
                positionMs = 900_000L,
            )
            assertEquals(PlexOfflineOutboxSyncer.ConflictResolution.SERVER_WINS, PlexOfflineOutboxSyncer.resolveConflict(blocked, server))
            assertTrue(PlexOfflineOutboxSyncer.retryBlocked(db, blocked, nowMs = 30_000L))

            val after = dao.getPending().single()
            assertEquals(10_000L, after.updatedAtEpochMs, "Manual retry must NOT advance user-event updatedAtEpochMs")
            assertEquals(30_000L, after.lastAttemptEpochMs, "Manual retry must record attempt time separately")
            assertEquals(blocked.queueRevision + 1L, after.queueRevision)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, after.syncState)
            assertEquals(PlexOfflineOutboxSyncer.ConflictResolution.SERVER_WINS, PlexOfflineOutboxSyncer.resolveConflict(after, server))

            // Replaying the stale blocked snapshot with the old queueRevision must be rejected.
            assertFalse(PlexOfflineOutboxSyncer.retryBlocked(db, blocked, nowMs = 31_000L))

            // End-to-end flush after retry evaluates SERVER_WINS and sends ZERO /:/timeline overwrite!
            val flushed = PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 35_000L })
            assertEquals(1, flushed)
            assertTrue(requests.none { it.url.encodedPath == "/:/timeline" })
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, dao.getByKey("p", "owner", "B", "film")?.syncState)

            // Retrying a BLOCKED row after a partial timeline acknowledgement restores TIMELINE_SENT and sends only /:/scrobble.
            requests.clear()
            val blockedAfterTimeline = PlexOfflineProgressOutboxEntity(
                profileId = "p",
                plexUserUuid = "owner",
                serverMachineId = "B",
                ratingKey = "partial-watched",
                positionMs = 4_900_000L,
                durationMs = 5_000_000L,
                markedWatched = true,
                updatedAtEpochMs = 15_000L,
                timelineSyncedAtEpochMs = 18_000L,
                syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
                failedOperation = PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED,
                lastHttpStatus = 404,
            )
            dao.upsert(blockedAfterTimeline)
            assertTrue(PlexOfflineOutboxSyncer.retryBlocked(db, blockedAfterTimeline, nowMs = 40_000L))
            val restored = assertNotNull(dao.getByKey("p", "owner", "B", "partial-watched"))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT, restored.syncState)
            assertEquals(15_000L, restored.updatedAtEpochMs)
            assertEquals(40_000L, restored.lastAttemptEpochMs)
            assertEquals(1, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { 41_000L }))
            assertEquals(listOf("/:/scrobble"), requests.map { it.url.encodedPath })
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun s04_staleConflictCardAndQueueRevisionRejectedAndProfileServerScopedQueriesIsolateEntries() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckProgressIdentity.oldCardShouldNotAcceptReplacementConflict.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val legacy = PlexOfflineOutboxSyncer.jellyfinServerId("https://screen.example.com")
            val card = PlexOfflineProgressOutboxEntity(
                profileId = "p",
                plexUserUuid = "u",
                serverMachineId = legacy,
                ratingKey = "stale",
                positionMs = 60_000L,
                durationMs = 5_000_000L,
                updatedAtEpochMs = 10_000L,
                syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                conflictRemotePositionMs = 90_000L,
            )
            dao.upsert(card)
            val shown = dao.listConflicts().single()

            // Replacement conflict arrives at updatedAtEpochMs = 30_000L.
            val replacement = card.copy(
                positionMs = 500_000L,
                updatedAtEpochMs = 30_000L,
                conflictRemotePositionMs = 900_000L,
            )
            dao.upsert(replacement)

            // Old UI conflict card MUST be rejected by both Use Server and Use Local!
            assertFalse(PlexOfflineOutboxSyncer.resolveConflictUseServer(db, shown, nowMs = 40_000L))
            assertFalse(PlexOfflineOutboxSyncer.resolveConflictUseLocal(db, shown, nowMs = 40_000L))

            val latest = assertNotNull(dao.getByKey("p", "u", legacy, "stale"))
            assertEquals(30_000L, latest.updatedAtEpochMs)
            assertEquals(500_000L, latest.positionMs)
            assertEquals(900_000L, latest.conflictRemotePositionMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT, latest.syncState)
            assertNull(latest.syncedAtEpochMs)
            assertEquals(1, dao.listConflicts().size)

            // Same updatedAtEpochMs with a bumped queueRevision must ALSO reject stale cards.
            dao.upsert(latest.copy(queueRevision = latest.queueRevision + 1L))
            assertFalse(PlexOfflineOutboxSyncer.resolveConflictUseServer(db, latest, nowMs = 41_000L))
            assertFalse(PlexOfflineOutboxSyncer.resolveConflictUseLocal(db, latest, nowMs = 41_000L))

            // Accepting the fresh replacement card succeeds once, then rejects duplicate clicks.
            val fresh = assertNotNull(dao.getByKey("p", "u", legacy, "stale"))
            assertTrue(PlexOfflineOutboxSyncer.resolveConflictUseServer(db, fresh, nowMs = 42_000L))
            assertFalse(PlexOfflineOutboxSyncer.resolveConflictUseServer(db, fresh, nowMs = 43_000L))

            // Profile + verified-server + provider-user scoped queries isolate Plex & Jellyfin entries cleanly.
            val jfServer = PlexOfflineOutboxSyncer.jellyfinServerId("https://screen.example.com", "JF1")
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p1", plexUserUuid = "plex-u1", serverMachineId = "srv-plex", ratingKey = "plex-p1",
                    positionMs = 10_000L, durationMs = 100_000L, updatedAtEpochMs = 50_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p1", plexUserUuid = "plex-other", serverMachineId = "srv-plex", ratingKey = "plex-p1-other-user",
                    positionMs = 10_000L, durationMs = 100_000L, updatedAtEpochMs = 50_500L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p1", plexUserUuid = "jf-u1", serverMachineId = jfServer, ratingKey = "jf-p1",
                    positionMs = 20_000L, durationMs = 100_000L, updatedAtEpochMs = 51_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
                    providerServerId = "JF1",
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p2", plexUserUuid = "plex-u2", serverMachineId = "srv-plex", ratingKey = "plex-p2",
                    positionMs = 30_000L, durationMs = 100_000L, updatedAtEpochMs = 52_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                ),
            )
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p1", plexUserUuid = "plex-u1", serverMachineId = "srv-other", ratingKey = "other-srv",
                    positionMs = 40_000L, durationMs = 100_000L, updatedAtEpochMs = 53_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
                ),
            )

            val scopedAll = PlexOfflineOutboxSyncer.getActionableForProfileAndServers(
                db = db,
                profileId = "p1",
                serverMachineIds = listOf("srv-plex", jfServer),
            )
            assertEquals(setOf("plex-p1", "plex-p1-other-user", "jf-p1"), scopedAll.map { it.ratingKey }.toSet())

            val allowedUsers = mapOf("srv-plex" to setOf("plex-u1"), jfServer to setOf("jf-u1"))
            val scopedAuthorized = PlexOfflineOutboxSyncer.getActionableForProfileAndServers(
                db = db,
                profileId = "p1",
                serverMachineIds = listOf("srv-plex", jfServer),
                allowedUsersByServer = allowedUsers,
            )
            assertEquals(setOf("plex-p1", "jf-p1"), scopedAuthorized.map { it.ratingKey }.toSet())
            assertEquals(
                listOf("plex-p1"),
                PlexOfflineOutboxSyncer.getConflictsForProfileAndServers(db, "p1", listOf("srv-plex", jfServer), allowedUsers).map { it.ratingKey },
            )
            assertEquals(
                listOf("jf-p1"),
                PlexOfflineOutboxSyncer.getBlockedForProfileAndServers(db, "p1", listOf("srv-plex", jfServer), allowedUsers).map { it.ratingKey },
            )
            assertTrue(PlexOfflineOutboxSyncer.getActionableForProfileAndServers(db, "p1", emptyList()).isEmpty())

            // Case-insensitive / whitespace-trimmed allowedUsersByServer keys still resolve cleanly (LOW #19).
            val mixedCaseAllowed = mapOf(" SRV-PLEX " to setOf("PLEX-U1"), jfServer.uppercase() to setOf(" JF-U1 "))
            assertEquals(
                setOf("plex-p1", "jf-p1"),
                PlexOfflineOutboxSyncer.getActionableForProfileAndServers(db, "p1", listOf("srv-plex", jfServer), mixedCaseAllowed).map { it.ratingKey }.toSet(),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun s03_retryBlockedOnOver30DayRowSurvivesTransientFailuresAndGuardsAllSixFlushUpdatesByQueueRevision() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var status = 503
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = if (req.url.encodedPath.startsWith("/library/metadata/")) {
                """{"MediaContainer":{"Metadata":[{"type":"movie","ratingKey":"old","title":"Old","viewCount":0,"viewOffset":0,"lastViewedAt":1}]}}"""
            } else {
                "{}"
            }
            val code = if (req.url.encodedPath == "/:/timeline") status else 200
            Response.Builder().request(req).code(code).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body(body.toResponseBody()).build()
        }.build()
        val client = PlexClient(IptvHttpClient(okClient))
        val dao = db.plexOfflineProgressOutboxDao()
        try {
            val nowMs = 1_800_000_000_000L
            val fortyDaysAgo = nowMs - 40L * 86_400_000L
            val oldBlocked = pending("old", fortyDaysAgo).copy(
                syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
                failedOperation = PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS,
                lastHttpStatus = 404,
            )
            dao.upsert(oldBlocked)
            assertTrue(PlexOfflineOutboxSyncer.retryBlocked(db, oldBlocked, nowMs = nowMs))
            val retried = assertNotNull(dao.getByKey("default", "owner", "B", "old"))
            assertEquals(fortyDaysAgo, retried.updatedAtEpochMs)
            assertEquals(nowMs, retried.lastAttemptEpochMs)

            // Transient 401/429/503 right after manual retry MUST NOT abandon the >30d row.
            for (code in listOf(401, 429, 503)) {
                status = code
                assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "Test TV", { nowMs + 1_000L }))
                val row = assertNotNull(dao.getByKey("default", "owner", "B", "old"))
                assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, row.syncState, "HTTP $code must not abandon retried >30d row")
                assertNull(row.syncedAtEpochMs)
            }

            // Backward clock skew in retryBlocked must not move lastAttemptEpochMs backwards.
            dao.upsert(retried.copy(syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED))
            val blockedAgain = assertNotNull(dao.getByKey("default", "owner", "B", "old"))
            assertTrue(PlexOfflineOutboxSyncer.retryBlocked(db, blockedAgain, nowMs = nowMs - 50_000L))
            assertEquals(nowMs, dao.getByKey("default", "owner", "B", "old")?.lastAttemptEpochMs)

            // Stale queueRevision at the SAME updatedAtEpochMs must be rejected by ALL 6 flush-side SQL updates.
            val row = pending("rev-guard", 20_000L).copy(queueRevision = 5L)
            dao.upsert(row)
            assertEquals(0, dao.markSyncedIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L, 21_000L))
            assertEquals(0, dao.markTimelineSyncedIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L, 21_000L))
            assertEquals(0, dao.markRetryableFailureIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L, "OP", 404, "err", true))
            assertEquals(0, dao.markBlockedIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L, "OP", 404, "err"))
            assertEquals(0, dao.markConflictIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L, true, 100L, 10L, "err"))
            assertEquals(0, dao.abandonIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 4L))
            assertEquals(5L, dao.getByKey("default", "owner", "B", "rev-guard")?.queueRevision)
            assertEquals(1, dao.markConflictIfRevisionMatches("default", "owner", "B", "rev-guard", 20_000L, 5L, true, 100L, 10L, "err"))
            assertEquals(6L, dao.getByKey("default", "owner", "B", "rev-guard")?.queueRevision)
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }
}
