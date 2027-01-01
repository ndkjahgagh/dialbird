package com.dialbird.app.plex

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class PlexOfflineOwnershipTest {
    private val base = "https://fixture.invalid"
    private val config = PlexConfig(
        enabled = true, serverMachineId = "B", accountToken = "synthetic", ownerUserUuid = "owner",
        activeHomeUserUuid = "owner", clientIdentifier = "fixture", wanBaseUrls = listOf(base),
    )
    private val requests = CopyOnWriteArrayList<Request>()
    private val db = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val dir = Files.createTempDirectory("plex-offline-").toFile()
    private val outbox = db.plexOfflineProgressOutboxDao()
    private var rewatchOffset = 0L
    private val okClient = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        requests.add(req)
        val status = if (req.header("X-Plex-Token") == "expired") 401 else 200
        val body = when (req.url.encodedPath) {
            "/library/metadata/100/allLeaves" -> """{"MediaContainer":{"Metadata":[
                {"type":"episode","ratingKey":"101","title":"Watched","viewCount":1,"viewOffset":$rewatchOffset,"grandparentRatingKey":"100"}
            ]}}"""
            "/library/metadata/newer" -> """{"MediaContainer":{"Metadata":[
                {"type":"episode","ratingKey":"newer","title":"Rewatch","viewCount":1,"viewOffset":30,"lastViewedAt":20}
            ]}}"""
            "/library/metadata/incomplete" -> """{"MediaContainer":{"Metadata":[{"ratingKey":"incomplete"}]}}"""
            "/library/metadata/replay" -> """{"MediaContainer":{"Metadata":[
                {"type":"episode","ratingKey":"replay","title":"Unwatched","viewCount":0}
            ]}}"""
            else -> """{"MediaContainer":{"size":0,"Metadata":[]}}"""
        }
        Response.Builder().request(req).code(status).message("Fixture").protocol(Protocol.HTTP_1_1)
            .body(body.toResponseBody()).build()
    }.build()
    private val client = PlexClient(IptvHttpClient(okClient))
    private val manager = PlexSmartDownloadManager(db, client, dir.absolutePath.toPath())

    @After
    fun close() {
        okClient.closeForTest()
        db.close()
        dir.deleteRecursively()
    }

    private suspend fun episode(server: String, user: String = "owner"): VodDownloadEntity {
        val rule = PlexDownloadRuleEntity(serverMachineId = server, seriesRatingKey = "100")
        db.plexDownloadRuleDao().upsert(rule)
        val id = VodDownloadManager.buildScopedPlexDownloadId("default", server, user, "plex_episode", "101")
        val media = File(dir, "episode-${server}-${user}.mp4").apply { writeText("fixture-${server}-${user}") }
        val row = VodDownloadEntity(
            downloadId = id, sourceId = "plex", itemKind = "plex_episode", itemId = "101", seriesId = "100",
            title = "Fixture", streamRef = "", localPath = media.absolutePath,
            status = VodDownloadEntity.STATUS_COMPLETED, plexServerMachineId = server, plexUserUuid = user,
        )
        db.vodDownloadDao().upsert(row)
        PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(dir.absolutePath.toPath(), id, rule)
        return row
    }

    private suspend fun assertIntact(row: VodDownloadEntity) {
        assertEquals(row, db.vodDownloadDao().getById(row.downloadId))
        assertEquals("fixture-${row.plexServerMachineId}-${row.plexUserUuid}", File(row.localPath).readText())
    }

    private fun pending(user: String, key: String, timestamp: Long) = PlexOfflineProgressOutboxEntity(
        plexUserUuid = user, serverMachineId = "B", ratingKey = key, positionMs = 10L,
        durationMs = 100L, updatedAtEpochMs = timestamp,
    )

    @Test
    fun serverWithoutRulesAndUnscopedFlushPreserveOtherServersWatchedFile() = runBlocking {
        val other = episode("A")
        outbox.upsert(pending("owner", "101", 100L).copy(
            serverMachineId = "A", markedWatched = true, syncedAtEpochMs = 102L,
        ))
        assertEquals(0, manager.evaluateAndSync(config, base, profileTokenResolver = { _, _ -> null }).prunedCount)
        assertEquals(0, manager.pruneWatchedAndSynced(profileId = "default"))
        assertEquals(0, manager.evaluateAndSync(config.copy(serverMachineId = ""), base).prunedCount)
        assertTrue(requests.isEmpty())
        assertIntact(other)
    }

    @Test
    fun matchingWatchedEpisodeIsRemovedOnlyForTheCurrentServerAndUser() = runBlocking {
        val otherServer = episode("A")
        val otherUser = episode("B", "other")
        val current = episode("B")
        assertEquals(0, manager.pruneWatchedAndSynced(profileId = "default", watchedRatingKeys = setOf("101")))
        assertEquals(1, manager.evaluateAndSync(config, base).prunedCount)
        assertFalse(File(current.localPath).exists())
        assertNull(db.vodDownloadDao().getById(current.downloadId))
        assertIntact(otherServer)
        assertIntact(otherUser)
    }

    @Test
    fun pruneSnapshotCannotDeleteANewerManualOrReplacedCopy() = runBlocking {
        val old = episode("B")
        manager.markManualDownload(old.downloadId)
        assertFalse(manager.pruneIfUnchanged(old, "B", watched = true))
        assertIntact(old)

        val stale = episode("B")
        val replacement = stale.copy(updatedAtEpochMs = stale.updatedAtEpochMs + 1)
        db.vodDownloadDao().upsert(replacement)
        assertFalse(manager.pruneIfUnchanged(stale, "B", watched = true))
        assertIntact(replacement)
        outbox.upsert(pending("owner", "101", 100L))
        assertFalse(manager.pruneIfUnchanged(replacement, "B", watched = true))
        assertIntact(replacement)
    }

    @Test
    fun pruningProjectionExcludesUnrelatedAccountsAndUnfinishedCopies() = runBlocking {
        val eligible = episode("B")
        episode("B", "guest")
        episode("A")
        val dao = db.vodDownloadDao()
        dao.upsert(eligible.copy(downloadId = "queued", status = VodDownloadEntity.STATUS_QUEUED))
        dao.upsert(eligible.copy(downloadId = "other", seriesId = "999"))
        dao.upsert(eligible.copy(downloadId = "movie", itemKind = "plex_movie"))
        assertEquals(listOf(eligible), dao.completedPlexEpisodes("default", "B", "100", "owner"))
        assertEquals(3, dao.completedPlexEpisodes("default", "B", null, null).size)
    }

    @Test
    fun legacyOwnershipAndManualMarkersCannotAuthorizeDeletion() = runBlocking {
        val current = episode("B")
        db.plexDownloadRuleDao().deleteByKey("default", "B", "100")
        val legacy = PlexDownloadRuleEntity(serverMachineId = "", seriesRatingKey = "100")
        db.plexDownloadRuleDao().upsert(legacy)
        PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(dir.absolutePath.toPath(), current.downloadId, legacy)
        assertEquals(0, manager.evaluateAndSync(config, base).prunedCount)
        assertIntact(current)
        manager.markManualDownload(current.downloadId)
        assertEquals(0, manager.evaluateAndSync(config, base).prunedCount)
        assertIntact(current)
    }

    @Test
    fun pendingProgressBeyondFirstPageProtectsTheFileUntilSynced() = runBlocking {
        val current = episode("B")
        repeat(200) { outbox.upsert(pending("absent", "old-$it", it.toLong())) }
        outbox.upsert(pending("", "101", 501L))
        assertEquals(0, manager.evaluateAndSync(config, base).prunedCount)
        assertIntact(current)
        outbox.markSyncedIfRevisionMatches("default", "", "B", "101", 501L, 0L, 502L)
        assertEquals(1, manager.evaluateAndSync(config, base).prunedCount)
        assertFalse(File(current.localPath).exists())
    }

    @Test
    fun previouslyWatchedEpisodeBeingReplayedRemainsOnDisk() = runBlocking {
        val current = episode("B")
        rewatchOffset = 30L
        assertEquals(0, manager.evaluateAndSync(config, base).prunedCount)
        assertIntact(current)
    }

    @Test
    fun newerServerRewatchWinsAndMalformedMetadataKeepsItsOutboxEntry() = runBlocking {
        outbox.upsert(pending("owner", "newer", 1_000L).copy(markedWatched = true))
        outbox.upsert(pending("owner", "incomplete", 2_000L).copy(markedWatched = true))
        assertEquals(1, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "TV", { 30_000L }))
        assertFalse(outbox.getByKey("default", "owner", "B", "newer")!!.markedWatched)
        assertEquals(listOf("incomplete"), outbox.getPending().map { it.ratingKey })
        assertTrue(requests.none { it.url.encodedPath.startsWith("/:/") })
        assertTrue(runCatching {
            PlexClient.parseMetadataDetail("""{"MediaContainer":{"Metadata":[{"ratingKey":"x","title":"Other"}]}}""", "y")
        }.isFailure)
        assertNull(PlexClient.parseMetadataDetail("""{"MediaContainer":{"size":0}}""", "x"))
    }

    private fun checkQueue(blocked: Int, rejected: Boolean = false) = runBlocking {
        repeat(blocked) { outbox.upsert(pending("absent", it.toString(), 1_000L + it)) }
        outbox.upsert(pending("owner", "replay", 1_000L + blocked))
        val cfg = if (rejected) config.copy(homeUserTokens = mapOf("absent" to "expired")) else config
        val flushed = PlexOfflineOutboxSyncer.flushPending(db, client, cfg, base, "Family TV", { 2_000L })
        assertEquals(1, flushed)
        assertNotNull(outbox.getByKey("default", "owner", "B", "replay")?.syncedAtEpochMs)
        assertEquals(blocked, outbox.getPendingOwnerBatch("B", "absent", limit = blocked + 1).size)
        val timeline = requests.single { it.url.encodedPath == "/:/timeline" }
        assertEquals("synthetic", timeline.header("X-Plex-Token"))
        assertEquals("Family TV", timeline.header("X-Plex-Device-Name"))
        assertEquals(PlexClient.PLEX_PLATFORM, timeline.header("X-Plex-Platform"))
        if (rejected) assertTrue(requests.any { it.header("X-Plex-Token") == "expired" })
    }

    @Test fun availableOwnerAtPosition200Control() = checkQueue(199)
    @Test fun availableOwnerAtPosition201StillSyncs() = checkQueue(200)
    @Test fun unauthorizedOwnerCannotStarveAnotherOwner() = checkQueue(200, rejected = true)

    @Test
    fun jellyfinProgressReplaysOnlyForItsOwnServerAndUserAndNeverUndoesTheServer() = runBlocking {
        val jellyfin = JellyfinConfig(enabled = true, serverUrl = "$base/jf/", userId = "u1", accessToken = "synthetic", deviceId = "d")
        val sent = CopyOnWriteArrayList<String>()
        var offline = true
        val jellyfinClient = JellyfinClient(IptvHttpClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (offline) throw java.io.IOException("unreachable")
            val id = req.url.pathSegments.last()
            if (req.method == "POST") {
                val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                sent += if ("PlayedItems" in req.url.encodedPath) "played:$id" else
                    "stopped:" + Regex("\"ItemId\":\"(\\w+)\"").find(body)!!.groupValues[1] + ":" +
                        Regex("\"PositionTicks\":(\\d+)").find(body)!!.groupValues[1]
            }
            val data = when (id) {
                "newer" -> """"LastPlayedDate":"1970-01-01T00:01:40Z","PlaybackPositionTicks":70000"""
                "seen" -> """"Played":true"""
                else -> """"LastPlayedDate":"1970-01-01T00:00:01Z""""
            }
            Response.Builder().request(req).code(if (id == "gone") 404 else 200).message("Fixture").protocol(Protocol.HTTP_1_1)
                .body("""{"Id":"$id","Name":"Film","Type":"Movie","UserData":{$data}}""".toResponseBody()).build()
        }.build()))
        val server = PlexOfflineOutboxSyncer.jellyfinServerId("$base/jf")
        fun row(key: String, user: String = "u1", serverId: String = server, watched: Boolean = false) =
            pending(user, key, 50_000L).copy(serverMachineId = serverId, markedWatched = watched)
        val rows = listOf(
            row("part"), row("done", watched = true), row("newer", watched = true), row("seen"), row("gone"),
            row("part", user = "u2"), row("part", serverId = PlexOfflineOutboxSyncer.jellyfinServerId("$base/other")),
        )
        rows.forEach { outbox.upsert(it) }
        suspend fun flush() = PlexOfflineOutboxSyncer.flushJellyfin(db, { jellyfinClient }, jellyfin, "TV", { 200_000L })
        suspend fun unsent() = rows.filter {
            outbox.getByKey(it.profileId, it.plexUserUuid, it.serverMachineId, it.ratingKey)?.syncedAtEpochMs == null
        }

        assertEquals(0, flush())
        assertEquals(rows, unsent())

        offline = false
        assertEquals(0, PlexOfflineOutboxSyncer.flushPending(db, client, config, base, "TV", { 200_000L }))
        assertEquals(4, flush())
        assertEquals(setOf("stopped:part:100000", "played:done"), sent.toSet())
        assertEquals(rows.takeLast(2), unsent())
    }
}
