package com.dialbird.app.jellyfin

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent regression suite for P03-data (verified Jellyfin server-ID outbox scoping across URL
 * rotation, mediaSourceId preservation in /Sessions/Playing/Stopped, unrelated host isolation,
 * and S03 write-rejection recovery on Jellyfin).
 * Adapted from diagnostic fixture AuditDeepJellyfin.
 */
class P03JellyfinOutboxIdentityTest {

    @Test
    fun p03_urlRotationDrainsVerifiedServerQueuePreservesMediaSourceIdAndRecoversFrom404Write() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        var stopStatus = 200
        val stoppedBodies = mutableListOf<String>()
        val readCalls = mutableListOf<String>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val isStopped = req.url.encodedPath.endsWith("/Stopped")
            if (isStopped) {
                val buf = Buffer()
                req.body?.writeTo(buf)
                stoppedBodies += buf.readUtf8()
            } else {
                readCalls += req.url.toString()
            }
            val body = if (isStopped) {
                "{}"
            } else {
                """{"Id":"film","Name":"A film","Type":"Movie","MediaSources":[{"Id":"version42"}],"UserData":{}}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(if (isStopped) stopStatus else 200)
                .message("Fixture")
                .body(body.toResponseBody())
                .build()
        }.build()
        val jf = JellyfinClient(IptvHttpClient(okClient))
        val cfgA = JellyfinConfig(
            enabled = true,
            serverUrl = "https://a.example.com",
            serverId = "S",
            userId = "u",
            accessToken = "srv-tok",
            deviceId = "d",
        )
        val cfgB = cfgA.copy(serverUrl = "https://b.example.com")
        val dao = db.plexOfflineProgressOutboxDao()
        val canonicalServerScope = PlexOfflineOutboxSyncer.jellyfinServerId(cfgA.serverUrl, cfgA.serverId)

        try {
            assertEquals("jellyfin:id:s", canonicalServerScope)
            assertEquals(canonicalServerScope, PlexOfflineOutboxSyncer.jellyfinServerId(cfgB.serverUrl, cfgB.serverId))

            // 1) Queue progress at address A with verified serverId; flush after rotating to address B.
            dao.queueNewProgress(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "u",
                    serverMachineId = canonicalServerScope,
                    providerServerId = "S",
                    ratingKey = "film",
                    positionMs = 90_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = 20_000L,
                ),
            )
            val flushedRotated = PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, cfgB, "Test TV", { 40_000L })
            assertEquals(1, flushedRotated)
            assertTrue(dao.getPending().isEmpty())
            assertEquals(1, stoppedBodies.size)
            assertTrue(
                stoppedBodies.single().contains("\"MediaSourceId\":\"version42\""),
                "Stopped report must carry version42 from MediaSources[0].Id: ${stoppedBodies.single()}",
            )
            assertTrue(readCalls.single().startsWith("https://b.example.com/"))

            // 2) Explicit queued mediaSourceId takes precedence over server primaryMediaSourceId.
            stoppedBodies.clear()
            dao.queueNewProgress(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "u",
                    serverMachineId = canonicalServerScope,
                    providerServerId = "S",
                    mediaSourceId = "version99",
                    ratingKey = "film",
                    positionMs = 120_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = 25_000L,
                ),
            )
            assertEquals(1, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, cfgA, "Test TV", { 41_000L }))
            assertTrue(
                stoppedBodies.single().contains("\"MediaSourceId\":\"version99\""),
                "Explicit queued mediaSourceId must win: ${stoppedBodies.single()}",
            )

            // 3) S03 on Jellyfin: rejected 404 write on /Stopped stays actionable and drains cleanly on 200 recovery.
            stoppedBodies.clear()
            stopStatus = 404
            dao.queueNewProgress(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "u",
                    serverMachineId = canonicalServerScope,
                    providerServerId = "S",
                    ratingKey = "film",
                    positionMs = 180_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = 30_000L,
                ),
            )
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, cfgA, "Test TV", { 42_000L }))
            val after404 = assertNotNull(dao.getByKey("p", "u", canonicalServerScope, "film"))
            assertNull(after404.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, after404.syncState)
            assertEquals(PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS, after404.failedOperation)
            assertEquals(404, after404.lastHttpStatus)
            assertEquals(1, dao.getPending().size)

            stoppedBodies.clear()
            stopStatus = 200
            assertEquals(1, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, cfgA, "Test TV", { 43_000L }))
            assertTrue(dao.getPending().isEmpty())
            assertEquals(43_000L, dao.getByKey("p", "u", canonicalServerScope, "film")?.syncedAtEpochMs)
            assertTrue(stoppedBodies.single().contains("\"MediaSourceId\":\"version42\""))
        } finally {
            db.close()
            okClient.closeForTest()
        }
    }

    @Test
    fun p03_unrelatedHostReusingOldAddressAndDifferentUserNeverDrainQueue() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requestUrls = mutableListOf<String>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requestUrls += req.url.toString()
            val body = if (req.url.encodedPath.endsWith("/Stopped")) {
                "{}"
            } else {
                """{"Id":"film","Name":"A film","Type":"Movie","MediaSources":[{"Id":"version42"}],"UserData":{}}"""
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("Fixture")
                .body(body.toResponseBody())
                .build()
        }.build()
        val jf = JellyfinClient(IptvHttpClient(okClient))
        val dao = db.plexOfflineProgressOutboxDao()
        val originalScope = PlexOfflineOutboxSyncer.jellyfinServerId("https://a.example.com", "S")
        val legacyUrlScope = PlexOfflineOutboxSyncer.jellyfinServerId("https://a.example.com")

        try {
            // Queue one canonical server-ID row AND one legacy URL-keyed row pinned to providerServerId="S".
            dao.queueNewProgress(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "u1",
                    serverMachineId = originalScope,
                    providerServerId = "S",
                    ratingKey = "film",
                    positionMs = 90_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = 20_000L,
                ),
            )
            dao.queueNewProgress(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "u1",
                    serverMachineId = legacyUrlScope,
                    providerServerId = "S",
                    ratingKey = "legacy-pinned",
                    positionMs = 60_000L,
                    durationMs = 1_800_000L,
                    updatedAtEpochMs = 21_000L,
                ),
            )

            // 1) Unrelated host reusing https://a.example.com with serverId="OTHER" MUST NOT drain either row.
            val unrelatedHost = JellyfinConfig(
                enabled = true,
                serverUrl = "https://a.example.com",
                serverId = "OTHER",
                userId = "u1",
                accessToken = "srv-tok",
                deviceId = "d",
            )
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, unrelatedHost, "Test TV", { 40_000L }))
            assertTrue(requestUrls.isEmpty())
            assertEquals(2, dao.getPending().size)

            // 2) Unverified host (blank serverId) reusing https://a.example.com MUST NOT drain pinned rows.
            val unverifiedHost = unrelatedHost.copy(serverId = "")
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, unverifiedHost, "Test TV", { 40_000L }))
            assertTrue(requestUrls.isEmpty())
            assertEquals(2, dao.getPending().size)

            // 3) Different user ("u2") on the original server MUST NOT drain u1's queue.
            val otherUser = JellyfinConfig(
                enabled = true,
                serverUrl = "https://b.example.com",
                serverId = "S",
                userId = "u2",
                accessToken = "srv-tok",
                deviceId = "d",
            )
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, otherUser, "Test TV", { 40_000L }))
            assertTrue(requestUrls.isEmpty())
            assertEquals(2, dao.getPending().size)

            // 4) Original account ("u1") migrating from https://a.example.com to https://b.example.com drains BOTH rows!
            val migrated = PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(
                db = db,
                previousServerUrl = "https://a.example.com",
                serverId = "S",
                userId = "u1",
            )
            assertEquals(1, migrated)
            val originalUserAtNewUrl = otherUser.copy(userId = "u1")
            assertEquals(2, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, originalUserAtNewUrl, "Test TV", { 45_000L }))
            assertTrue(dao.getPending().isEmpty())
        } finally {
            db.close()
            okClient.closeForTest()
        }
    }
}
