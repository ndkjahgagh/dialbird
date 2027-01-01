package com.dialbird.app.plex

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Round-2 permanent regression suite for P03-data:
 * - Unpinned v22 legacy Jellyfin outbox rows (blank providerServerId) are NEVER adopted onto a
 *   replacement server at the same URL unless allowUnpinnedLegacy = true (explicit continuity).
 * - Key collisions during scope migration NEVER overwrite or reopen a destination row whose
 *   updatedAtEpochMs >= source.updatedAtEpochMs even when the destination is already SYNCED.
 * Converted from diagnostic probe RecheckProgressIdentity.
 */
class P03JellyfinOutboxRegressionTest {

    private val url = "https://screen.example.com"
    private val legacy = PlexOfflineOutboxSyncer.jellyfinServerId(url)

    private fun legacyRow(id: String, updatedAtMs: Long = 10_000L, positionMs: Long = 60_000L) =
        PlexOfflineProgressOutboxEntity(
            profileId = "p",
            plexUserUuid = "u",
            serverMachineId = legacy,
            ratingKey = id,
            positionMs = positionMs,
            durationMs = 5_000_000L,
            updatedAtEpochMs = updatedAtMs,
        )

    @Test
    fun p03_unpinnedLegacyRowNotAdoptedByReplacementHostAndRemainsHeldUntilExplicitContinuity() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckProgressIdentity.migratedLegacyRowAndReplacementHost.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requestUrls = mutableListOf<String>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requestUrls += req.url.toString()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody())
                .build()
        }.build()
        val jf = JellyfinClient(IptvHttpClient(okClient))
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            // A real v22 URL row is assigned providerServerId="" by MIGRATION_22_23.
            dao.upsert(legacyRow("v22"))
            dao.upsert(legacyRow("pinned").copy(providerServerId = "S"))

            // Replacement host "OTHER" at the exact same URL MUST NOT adopt either row.
            val moved = PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(db, url, "OTHER", "u")
            val targetOther = PlexOfflineOutboxSyncer.jellyfinServerId(url, "OTHER")
            assertEquals(0, moved)
            assertNull(dao.getByKey("p", "u", targetOther, "v22"))
            assertNull(dao.getByKey("p", "u", targetOther, "pinned"))
            // Both rows stay visibly held in the legacy scope.
            assertNotNull(dao.getByKey("p", "u", legacy, "v22"))
            assertNotNull(dao.getByKey("p", "u", legacy, "pinned"))

            // flushJellyfin on replacement host "OTHER" must also refuse to adopt or flush either row.
            val otherCfg = JellyfinConfig(
                enabled = true,
                serverUrl = url,
                serverId = "OTHER",
                userId = "u",
                accessToken = "srv-tok",
                deviceId = "d",
            )
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, otherCfg, "Test TV", { 20_000L }))
            assertTrue(requestUrls.isEmpty())
            assertNotNull(dao.getByKey("p", "u", legacy, "v22"))
            assertNotNull(dao.getByKey("p", "u", legacy, "pinned"))

            // When continuity is explicitly proven (allowUnpinnedLegacy = true) for server "S", both rows migrate cleanly.
            val explicitMoved = PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(
                db = db,
                previousServerUrl = url,
                serverId = "S",
                userId = "u",
                allowUnpinnedLegacy = true,
            )
            val targetS = PlexOfflineOutboxSyncer.jellyfinServerId(url, "S")
            assertEquals(2, explicitMoved)
            assertEquals("S", dao.getByKey("p", "u", targetS, "v22")?.providerServerId)
            assertEquals("S", dao.getByKey("p", "u", targetS, "pinned")?.providerServerId)
            assertEquals(1L, dao.getByKey("p", "u", targetS, "v22")?.queueRevision)
            assertEquals(1L, dao.getByKey("p", "u", targetS, "pinned")?.queueRevision)
            assertNull(dao.getByKey("p", "u", legacy, "v22"))
            assertNull(dao.getByKey("p", "u", legacy, "pinned"))
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }

    @Test
    fun p03_oldScopeCollisionNeverOverwritesOrReopensNewerSyncedDestination() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckProgressIdentity.oldScopeShouldNotReopenNewerAcknowledgment.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val target = PlexOfflineOutboxSyncer.jellyfinServerId(url, "S")
            val prior = legacyRow("both", updatedAtMs = 10_000L, positionMs = 60_000L).copy(providerServerId = "S")
            dao.upsert(prior)
            dao.upsert(
                prior.copy(
                    serverMachineId = target,
                    positionMs = 300_000L,
                    updatedAtEpochMs = 40_000L,
                    syncedAtEpochMs = 41_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED,
                ),
            )

            val migrated = PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(db, url, "S", "u")
            val current = assertNotNull(dao.getByKey("p", "u", target, "both"))
            assertEquals(0, migrated, "Stale older legacy row must NOT increment migrated or overwrite destination")
            assertEquals(300_000L, current.positionMs)
            assertEquals(40_000L, current.updatedAtEpochMs)
            assertEquals(41_000L, current.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, current.syncState)
            assertTrue(dao.getPending().isEmpty(), "Newer acknowledged position must NOT be reopened")
            assertNull(dao.getByKey("p", "u", legacy, "both"), "Stale older legacy row must be retired")
        } finally {
            db.close()
        }
    }

    @Test
    fun p03_collisionEqualTimestampKeepsSyncedAndStrictlyNewerLegacyRowMigrates() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val target = PlexOfflineOutboxSyncer.jellyfinServerId(url, "S")

            // Equal updatedAtEpochMs (40_000L) against SYNCED destination -> keep SYNCED, retire legacy, migrated = 0.
            val equalLegacy = legacyRow("eq", updatedAtMs = 40_000L, positionMs = 120_000L).copy(providerServerId = "S")
            dao.upsert(equalLegacy)
            dao.upsert(
                equalLegacy.copy(
                    serverMachineId = target,
                    positionMs = 300_000L,
                    syncedAtEpochMs = 41_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED,
                ),
            )

            // Strictly newer legacy row (50_000L > 40_000L) -> migrates over older SYNCED destination, migrated = 1.
            val newerLegacy = legacyRow("newer", updatedAtMs = 50_000L, positionMs = 600_000L).copy(providerServerId = "S")
            dao.upsert(newerLegacy)
            dao.upsert(
                newerLegacy.copy(
                    serverMachineId = target,
                    positionMs = 300_000L,
                    updatedAtEpochMs = 40_000L,
                    syncedAtEpochMs = 41_000L,
                    syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED,
                    queueRevision = 3L,
                ),
            )

            val migrated = PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(db, url, "S", "u")
            assertEquals(1, migrated)

            val eqCurrent = assertNotNull(dao.getByKey("p", "u", target, "eq"))
            assertEquals(300_000L, eqCurrent.positionMs)
            assertEquals(41_000L, eqCurrent.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, eqCurrent.syncState)
            assertNull(dao.getByKey("p", "u", legacy, "eq"))

            val newerCurrent = assertNotNull(dao.getByKey("p", "u", target, "newer"))
            assertEquals(600_000L, newerCurrent.positionMs)
            assertEquals(50_000L, newerCurrent.updatedAtEpochMs)
            assertNull(newerCurrent.syncedAtEpochMs)
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, newerCurrent.syncState)
            assertEquals(4L, newerCurrent.queueRevision)
            assertNull(dao.getByKey("p", "u", legacy, "newer"))
        } finally {
            db.close()
        }
    }

    @Test
    fun p03_caseChangedUserMigratesSameTimestampWatchedWinsAndBlankCanonicalPinRefusedOnFlush() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val requestUrls = mutableListOf<String>()
        val okClient = OkHttpClient.Builder().addInterceptor { chain ->
            requestUrls += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build()
        val jf = JellyfinClient(IptvHttpClient(okClient))
        try {
            val dao = db.plexOfflineProgressOutboxDao()
            val target = PlexOfflineOutboxSyncer.jellyfinServerId(url, "S")

            // Case-changed Jellyfin user ID ("USER-1" stored, "user-1" requested) + equal-ts markedWatched upgrade.
            dao.upsert(legacyRow("watch-eq", updatedAtMs = 40_000L, positionMs = 4_900_000L).copy(plexUserUuid = "USER-1", providerServerId = "S", markedWatched = true))
            dao.upsert(legacyRow("watch-eq", updatedAtMs = 40_000L, positionMs = 300_000L).copy(plexUserUuid = "USER-1", serverMachineId = target, providerServerId = "S", markedWatched = false))
            assertEquals(1, PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(db, url, "S", "user-1"))
            val upgraded = assertNotNull(dao.getByKey("p", "USER-1", target, "watch-eq"))
            assertTrue(upgraded.markedWatched)
            assertEquals(4_900_000L, upgraded.positionMs)
            assertNull(dao.getByKey("p", "USER-1", legacy, "watch-eq"))

            // Unpinned row sitting directly under canonical jellyfin:id: scope must NOT flush with active token.
            dao.upsert(
                PlexOfflineProgressOutboxEntity(
                    profileId = "p",
                    plexUserUuid = "user-1",
                    serverMachineId = target,
                    ratingKey = "unpinned-canonical",
                    positionMs = 120_000L,
                    durationMs = 1_000_000L,
                    updatedAtEpochMs = 50_000L,
                    providerServerId = "",
                ),
            )
            val cfg = JellyfinConfig(enabled = true, serverUrl = url, serverId = "S", userId = "user-1", accessToken = "tok", deviceId = "d")
            dao.deleteByKey("p", "USER-1", target, "watch-eq")
            assertEquals(0, PlexOfflineOutboxSyncer.flushJellyfin(db, { jf }, cfg, "Test TV", { 60_000L }))
            assertTrue(requestUrls.isEmpty())
            assertNull(dao.getByKey("p", "user-1", target, "unpinned-canonical")?.syncedAtEpochMs)
        } finally {
            okClient.closeForTest()
            db.close()
        }
    }
}
