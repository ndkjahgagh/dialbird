package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.SyncedChannelPref
import com.dialbird.app.data.config.SyncedFavorite
import com.dialbird.app.data.config.SyncedGroupPref
import com.dialbird.app.data.config.SyncedWatchProgress
import com.dialbird.app.data.config.UserSyncIdentity
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncTombstoneState
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave0RoomV24ContractsTest {

    @Test
    fun migration22To23BackfillsOutboxClearsM3uAndDispatcharrValidatorsAndPreservesExistingData() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-22-23-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 22) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone, lineupDigest, rawLineupDigest) VALUES " +
                        "('m3u1', 'M3U', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 100, 1, 0, '', 'etag-m', 'lm-m', 'e-m', 'elm-m', '', 'ld-m', 'rld-m'), " +
                        "('disp1', 'Disp', 'DISPATCHARR', 'CURATED_PASSTHROUGH', 1, 1, 0, 0, '', 0, 1, 100, 1, 0, '', 'etag-d', 'lm-d', 'e-d', 'elm-d', '', 'ld-d', 'rld-d'), " +
                        "('xt1', 'Xtream', 'XTREAM', 'CURATED_PASSTHROUGH', 2, 1, 0, 0, '', 0, 1, 100, 1, 0, '', 'etag-x', 'lm-x', 'e-x', 'elm-x', '', 'ld-x', 'rld-x')",
                )
                conn.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) VALUES " +
                        "('ch22', 'm3u1', 'ref', 'news.us', 'news.us', 'News', 'News HD', 'News', 'News', 'visible', '', 'NEWS', 'News', 'news', '', 1, 1080, 0, '', 0, '', '', '', 'news', ' news ', 0)",
                )
                conn.execSQL(
                    "INSERT INTO recordings (id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs, status, detail) VALUES " +
                        "('rec22', 'ch22', 'm3u1', 'News HD', 'News', 'news', 'Evening News', 1000, 2000, 'Scheduled', '')",
                )
                conn.execSQL(
                    "INSERT INTO plex_offline_progress_outbox (profileId, plexUserUuid, serverMachineId, ratingKey, positionMs, durationMs, " +
                        "markedWatched, updatedAtEpochMs, syncedAtEpochMs, retryCount, lastError) VALUES " +
                        "('default', 'u1', 'srv1', 'k_pending', 1000, 5000, 0, 100, NULL, 0, ''), " +
                        "('default', 'u1', 'srv1', 'k_synced', 2000, 5000, 1, 101, 500, 0, ''), " +
                        "('default', 'u1', 'srv1', 'k_abandoned', 3000, 5000, 0, 102, NULL, 10, 'abandoned')",
                )
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)

                // Playlist validators cleared for M3U + Dispatcharr, preserved for Xtream.
                val m3u = assertNotNull(db.playlistSourceDao().getById("m3u1"))
                assertEquals("", m3u.playlistEtag)
                assertEquals("", m3u.playlistLastModified)
                assertEquals("", m3u.lineupDigest)
                assertEquals("", m3u.rawLineupDigest)
                assertEquals("e-m", m3u.epgEtag)

                val disp = assertNotNull(db.playlistSourceDao().getById("disp1"))
                assertEquals("", disp.playlistEtag)
                assertEquals("", disp.playlistLastModified)
                assertEquals("", disp.lineupDigest)
                assertEquals("", disp.rawLineupDigest)

                val xt = assertNotNull(db.playlistSourceDao().getById("xt1"))
                assertEquals("etag-x", xt.playlistEtag)
                assertEquals("lm-x", xt.playlistLastModified)
                assertEquals("ld-x", xt.lineupDigest)
                assertEquals("rld-x", xt.rawLineupDigest)

                // Channels and recordings receive clean defaults.
                val ch = assertNotNull(db.channelDao().getById("ch22"))
                assertFalse(ch.catchupDisabled)
                val rec = assertNotNull(db.recordingDao().find("rec22"))
                assertFalse(rec.userOverridden)
                assertEquals("", rec.programUid)

                // Outbox backfill sets SYNCED, ABANDONED, and PENDING cleanly.
                val outbox = db.plexOfflineProgressOutboxDao()
                val pending = assertNotNull(outbox.getByKey("default", "u1", "srv1", "k_pending"))
                assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, pending.syncState)
                assertEquals(PlexOfflineProgressOutboxEntity.ACTION_PROGRESS, pending.actionType)
                assertEquals(0, pending.lastHttpStatus)
                assertEquals("", pending.mediaSourceId)

                val synced = assertNotNull(outbox.getByKey("default", "u1", "srv1", "k_synced"))
                assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, synced.syncState)

                val abandoned = assertNotNull(outbox.getByKey("default", "u1", "srv1", "k_abandoned"))
                assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_ABANDONED, abandoned.syncState)
                assertEquals(listOf("k_pending"), outbox.listPendingForServer("srv1").map { it.ratingKey })
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun newV23DaosOutboxStateTransitionsIndexedProgressAndOverloadedRecordingUpdateWork() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            // 1. SyncApplyCheckpointDao (S02)
            val cpDao = db.syncApplyCheckpointDao()
            val cp = SyncApplyCheckpointEntity("cp-1", "op-1", SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED, 10_000L, "{}", 10_001L)
            cpDao.upsert(cp)
            assertEquals(cp, cpDao.getById("cp-1"))
            assertEquals(1, cpDao.getAll().size)
            cpDao.deleteById("cp-1")
            assertNull(cpDao.getById("cp-1"))

            // 2. PlexOfflineProgressOutboxDao (S03, S04, P03)
            val outbox = db.plexOfflineProgressOutboxDao()
            val row1 = PlexOfflineProgressOutboxEntity(
                profileId = "default",
                plexUserUuid = "u1",
                serverMachineId = "jellyfin:https://old.example.invalid",
                ratingKey = "item-1",
                positionMs = 60_000L,
                durationMs = 300_000L,
                markedWatched = true,
                updatedAtEpochMs = 1_000L,
                mediaSourceId = "ms-1",
            )
            outbox.upsert(row1)
            assertEquals(0, outbox.markTimelineSyncedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 9L, 1_500L))
            assertEquals(1, outbox.markTimelineSyncedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 0L, 1_500L))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT, outbox.getByKey("default", "u1", row1.serverMachineId, "item-1")?.syncState)
            assertEquals(0, outbox.markRetryableFailureIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 0L, "MARK_WATCHED", 404, "HTTP 404", true))
            assertEquals(1, outbox.markRetryableFailureIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 1L, "MARK_WATCHED", 404, "HTTP 404", true))
            assertEquals(0, outbox.markBlockedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 1L, "MARK_WATCHED", 404, "HTTP 404"))
            assertEquals(1, outbox.markBlockedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 2L, "MARK_WATCHED", 404, "HTTP 404"))
            assertEquals(0, outbox.listPendingForServer(row1.serverMachineId).size)
            assertEquals(1, outbox.listBlockedForServer(row1.serverMachineId).size)
            assertEquals(1, outbox.countUnresolvedForItem(row1.serverMachineId, "u1", "default", "item-1"))
            assertTrue(outbox.hasPendingForDownload("default", "u1", row1.serverMachineId, "item-1"))
            // retryBlockedRow enforces queueRevision & monotonic MAX(lastAttemptEpochMs, :nowMs).
            assertEquals(0, outbox.retryBlockedRow("default", "u1", row1.serverMachineId, "item-1", 1_000L, 2L, 4_000L))
            assertEquals(1, outbox.retryBlockedRow("default", "u1", row1.serverMachineId, "item-1", 1_000L, 3L, 4_000L))
            val retriedRow1 = assertNotNull(outbox.getByKey("default", "u1", row1.serverMachineId, "item-1"))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT, retriedRow1.syncState)
            assertEquals(4_000L, retriedRow1.lastAttemptEpochMs)
            assertEquals(4L, retriedRow1.queueRevision)
            assertEquals(1, outbox.markBlockedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 4L, "MARK_WATCHED", 404, "HTTP 404"))
            assertEquals(1, outbox.retryBlockedRow("default", "u1", row1.serverMachineId, "item-1", 1_000L, 5L, 2_000L))
            assertEquals(4_000L, outbox.getByKey("default", "u1", row1.serverMachineId, "item-1")?.lastAttemptEpochMs)
            assertEquals(1, outbox.markBlockedIfRevisionMatches("default", "u1", row1.serverMachineId, "item-1", 1_000L, 6L, "MARK_WATCHED", 404, "HTTP 404"))

            // Conflict flow (S04)
            val row2 = row1.copy(ratingKey = "item-2", updatedAtEpochMs = 2_000L, markedWatched = false)
            outbox.upsert(row2)
            assertEquals(0, outbox.markConflictIfRevisionMatches("default", "u1", row2.serverMachineId, "item-2", 2_000L, 9L, true, 120_000L, 1_999L, "diverged"))
            assertEquals(1, outbox.markConflictIfRevisionMatches("default", "u1", row2.serverMachineId, "item-2", 2_000L, 0L, true, 120_000L, 1_999L, "diverged"))
            assertEquals(1, outbox.listConflicts().size)
            assertEquals(0, outbox.listPendingForServer(row2.serverMachineId).size)
            // Stale updatedAtEpochMs AND stale queueRevision must be rejected (S04).
            assertEquals(0, outbox.resolveConflictUseLocal("default", "u1", row2.serverMachineId, "item-2", 1_999L, 1L, 3_000L))
            assertEquals(0, outbox.resolveConflictUseLocal("default", "u1", row2.serverMachineId, "item-2", 2_000L, 0L, 3_000L))
            assertEquals(1, outbox.resolveConflictUseLocal("default", "u1", row2.serverMachineId, "item-2", 2_000L, 1L, 3_000L))
            val resolvedLocal = assertNotNull(outbox.getByKey("default", "u1", row2.serverMachineId, "item-2"))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING, resolvedLocal.syncState)
            assertEquals(2L, resolvedLocal.queueRevision)
            assertTrue(resolvedLocal.baselineKnown)
            assertTrue(resolvedLocal.baselineWatched)
            assertEquals(120_000L, resolvedLocal.baselinePositionMs)
            // resolveConflictUseServer stale vs exact revision.
            val row3 = row1.copy(ratingKey = "item-3", updatedAtEpochMs = 2_500L, markedWatched = false, syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT)
            outbox.upsert(row3)
            assertEquals(0, outbox.resolveConflictUseServer("default", "u1", row3.serverMachineId, "item-3", 2_500L, 9L, 3_500L))
            assertEquals(1, outbox.resolveConflictUseServer("default", "u1", row3.serverMachineId, "item-3", 2_500L, 0L, 3_500L))
            assertEquals(PlexOfflineProgressOutboxEntity.SYNC_STATE_SYNCED, outbox.getByKey("default", "u1", row3.serverMachineId, "item-3")?.syncState)
            assertEquals(1L, outbox.getByKey("default", "u1", row3.serverMachineId, "item-3")?.queueRevision)

            // Scope migration collision safety (P03): mismatched providerServerId & unpinned legacy rows are held.
            val mismatched = row1.copy(ratingKey = "item-mismatch", providerServerId = "DIFFERENT", updatedAtEpochMs = 2_600L)
            outbox.upsert(mismatched)
            assertEquals(
                0,
                outbox.migrateServerScope(
                    oldServerMachineId = row1.serverMachineId,
                    newServerMachineId = "jellyfin:id:abc123",
                    providerServerId = "abc123",
                    homeUserId = "u1",
                    allowUnpinnedLegacy = false,
                ),
            )
            assertEquals(
                2,
                outbox.migrateServerScope(
                    oldServerMachineId = row1.serverMachineId,
                    newServerMachineId = "jellyfin:id:abc123",
                    providerServerId = "abc123",
                    homeUserId = "u1",
                    allowUnpinnedLegacy = true,
                ),
            )
            assertNotNull(outbox.getByKey("default", "u1", row1.serverMachineId, "item-mismatch"))
            assertEquals(0, outbox.listActionableForServer("jellyfin:id:abc123").count { it.ratingKey == "item-mismatch" })
            assertEquals(2, outbox.listActionableForServer("jellyfin:id:abc123").size)

            // 3. Channel staging -> live & readCatalogPage preserve catchupDisabled (T02)
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity("src-1", "M3U", SourceType.M3U_PLAYLIST.name, ClassificationMode.CURATED_PASSTHROUGH.name),
            )
            val chEntity = ChannelEntity(
                channelId = "ch-no-cu",
                sourceId = "src-1",
                streamRef = "ref",
                title = "No Catchup",
                catchupDisabled = true,
            )
            db.channelDao().insertStagingBatch(listOf(chEntity.toStaging("src-1__staging")))
            db.channelDao().commitStagingChannels("src-1__staging", "src-1")
            assertTrue(assertNotNull(db.channelDao().getById("ch-no-cu")).catchupDisabled)
            assertTrue(db.channelDao().readCatalogPage(0L, 10).single().channel.catchupDisabled)

            // 4. DispatcharrPendingBookingDao (D01)
            val pendingDao = db.dispatcharrPendingBookingDao()
            val booking = DispatcharrPendingBookingEntity(
                requestId = "req-1",
                sourceId = "src-d",
                channelId = 42,
                programTitle = "Finals",
                rawStartEpochSec = 1000L,
                rawEndEpochSec = 4600L,
                paddedStartEpochSec = 940L,
                paddedEndEpochSec = 5200L,
                submittedAtEpochMs = 5_000L,
                status = DispatcharrPendingBookingEntity.STATUS_CHECKING,
            )
            pendingDao.upsert(booking)
            assertEquals(1, pendingDao.getAllPending().size)
            assertEquals(1, pendingDao.updateStatus("req-1", DispatcharrPendingBookingEntity.STATUS_MATCHED, 99, ""))
            assertEquals(0, pendingDao.getAllPending().size)
            assertEquals(99, pendingDao.getByRequestId("req-1")?.matchedRecordingId)
            // quarantineMismatchedForSource quarantines blank & mismatched destination keys while leaving matches alone.
            pendingDao.upsert(booking.copy(requestId = "req-legacy", destinationBindingKey = ""))
            pendingDao.upsert(booking.copy(requestId = "req-other", destinationBindingKey = "bind-old"))
            pendingDao.upsert(booking.copy(requestId = "req-ok", destinationBindingKey = "bind-cur"))
            assertEquals(2, pendingDao.quarantineMismatchedForSource("src-d", "bind-cur", "Destination changed"))
            assertEquals(DispatcharrPendingBookingEntity.STATUS_QUARANTINED, pendingDao.getByRequestId("req-legacy")?.status)
            assertEquals(DispatcharrPendingBookingEntity.STATUS_QUARANTINED, pendingDao.getByRequestId("req-other")?.status)
            assertEquals(DispatcharrPendingBookingEntity.STATUS_CHECKING, pendingDao.getByRequestId("req-ok")?.status)
            // getAllPending surfaces quarantined rows alongside active ones.
            assertEquals(3, pendingDao.getAllPending().size)

            // 5. PlaybackProgressDao indexed batch operations across >450 keys (D03 / Section 9)
            val progDao = db.playbackProgressDao()
            val keys = (1..500).map { "recording:rec-$it" }
            progDao.upsertAll(
                keys.map { k ->
                    PlaybackProgressEntity(
                        itemKey = k,
                        itemType = "recording",
                        itemId = k.removePrefix("recording:"),
                        title = k,
                        positionMs = 1_000L,
                        durationMs = 10_000L,
                        updatedAtEpochMs = 500L,
                        profileId = "default",
                    )
                },
            )
            progDao.upsert(
                PlaybackProgressEntity(
                    itemKey = "recording:rec-1",
                    itemType = "recording",
                    itemId = "rec-1",
                    title = "recording:rec-1",
                    positionMs = 2_000L,
                    durationMs = 10_000L,
                    updatedAtEpochMs = 600L,
                    profileId = "kids",
                ),
            )
            assertEquals(2, progDao.getByKeyAllProfiles("recording:rec-1").size)
            assertEquals(501, progDao.getByKeysAllProfiles(keys).size)
            val plan = mutableListOf<String>()
            db.useReaderConnection { conn ->
                conn.usePrepared("EXPLAIN QUERY PLAN SELECT * FROM playback_progress WHERE itemKey = 'recording:rec-1'") { stmt ->
                    while (stmt.step()) plan += stmt.getText(3)
                }
            }
            assertTrue(plan.any { "index_playback_progress_itemKey" in it }, "Expected itemKey index plan, got: $plan")
            assertEquals(501, progDao.deleteByKeysAllProfiles(keys))
            assertTrue(progDao.getByKeysAllProfiles(keys).isEmpty())

            // 6. ReminderDao.markFiredIfTriggerMatches (D06)
            val remDao = db.reminderDao()
            remDao.upsert(ReminderEntity("rem-1", "Game", "", "ch-no-cu", "g1", triggerEpochSec = 2_000L, fired = false))
            assertEquals(0, remDao.markFiredIfTriggerMatches("rem-1", expectedTriggerEpochSec = 1_000L))
            assertFalse(assertNotNull(remDao.getById("rem-1")).fired)
            assertEquals(1, remDao.markFiredIfTriggerMatches("rem-1", expectedTriggerEpochSec = 2_000L))
            assertTrue(assertNotNull(remDao.getById("rem-1")).fired)

            // 7. RecordingDao retiming overload & userOverridden guard (D07)
            val recDao = db.recordingDao()
            val rec = Recording(
                id = "r-auto",
                channelId = "ch-no-cu",
                sourceId = "src-1",
                channelTitle = "No Catchup",
                groupKey = "g",
                feedKey = "f",
                title = "Original",
                startMs = 10_000L,
                endMs = 20_000L,
                status = Recording.SCHEDULED,
                autoRuleId = "rule-1",
            )
            recDao.insert(rec)
            assertEquals(1, recDao.updateScheduledWindow("r-auto", 15_000L, 25_000L, "Shifted", "uid-1"))
            assertEquals("Shifted", recDao.find("r-auto")?.title)
            assertEquals("uid-1", recDao.find("r-auto")?.programUid)
            assertEquals(1, recDao.markUserOverridden("r-auto", true))
            assertEquals(0, recDao.updateScheduledWindow("r-auto", 30_000L, 40_000L, "ShouldNotApply", "uid-2"))
            assertEquals(15_000L, recDao.find("r-auto")?.startMs)
            // Legacy 5-param padding overload stays fully operational.
            assertEquals(1, recDao.updateScheduledWindow("r-auto", 14_000L, 26_000L, 1, 1))
            assertEquals(14_000L, recDao.find("r-auto")?.startMs)

            // 8. LocalMediaDao across all 5 tables (G01)
            val lmDao = db.localMediaDao()
            lmDao.upsertRoot(
                LocalMediaRootEntity(
                    rootId = "root-1",
                    deviceId = "dev-1",
                    platformAccessRef = "ref://movies",
                    displayName = "USB Movies",
                    scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                    permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                    volumeId = "VOL-ABCD",
                ),
            )
            lmDao.upsertAssets(
                listOf(
                    LocalMediaAssetEntity("a-1", "root-1", "fid-1", "Film.mkv", "Film.mkv", "video/x-matroska", 1024L, 100L, "fp-1"),
                    LocalMediaAssetEntity("a-sub", "root-1", "fid-2", "Film.en.srt", "Film.en.srt", "application/x-subrip", 64L, 100L, "fp-2", mediaKind = LocalMediaAssetEntity.KIND_SUBTITLE),
                ),
            )
            lmDao.upsertEditions(
                listOf(
                    LocalMediaEditionEntity("ed-1", "root-1", "wg-1", "Film", "Director's Cut", 2024, 7_200_000L, """["a-1"]"""),
                ),
            )
            lmDao.upsertTracks(
                listOf(
                    LocalMediaTrackEntity("tr-1", "ed-1", "a-sub", LocalMediaTrackEntity.KIND_SUBTITLE, "en", "sdh", "English SDH", isSdh = true),
                ),
            )
            lmDao.upsertProgress(
                LocalMediaProgressEntity("default", "ed-1", "a-1", 45_000L, 45_000L, 7_200_000L, false, 1L, 9_000L),
            )
            assertEquals(1, lmDao.getAllRoots().size)
            assertEquals(2, lmDao.getAssetsForRoot("root-1").size)
            assertEquals(1, lmDao.getEditionsForRoot("root-1").size)
            assertEquals(1, lmDao.getTracksForEdition("ed-1").size)
            assertEquals(45_000L, lmDao.getProgress("default", "ed-1")?.confirmedPartPositionMs)
            lmDao.deleteTracksForRoot("root-1")
            assertTrue(lmDao.getTracksForEdition("ed-1").isEmpty())

            // 9. WorkCopyGroupingDao (G02)
            val wgDao = db.workCopyGroupingDao()
            wgDao.upsert(WorkCopyGroupingOverrideEntity("copy:plex:1", overrideGroupId = "grp-a", separated = false, preferredRank = 1, updatedAtEpochMs = 1_000L))
            assertEquals("grp-a", wgDao.getByCopyKey("copy:plex:1")?.overrideGroupId)

            // 10. EpgProgramDao T01 pre-commit coverage queries
            val epgDao = db.epgProgramDao()
            epgDao.insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "src-1", tvgIdLower = "c1", startEpochSec = 100L, endEpochSec = 3700L, title = "A", feedKey = 11L),
                    EpgProgramEntity(sourceId = "src-1", tvgIdLower = "c2", startEpochSec = 100L, endEpochSec = 3700L, title = "B", feedKey = 11L),
                ),
            )
            assertEquals(2, epgDao.countLiveProgramsForFeed("src-1", 11L))
            assertEquals(2, epgDao.countDistinctLiveChannelsForFeed("src-1", 11L, 0L, 5000L))
            assertEquals(2, epgDao.listLiveWindowForFeed("src-1", 11L, 0L, 5000L).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun userSyncModelsDeletionPublishedAtOmittedWhenZeroAndPreservedAcrossTranslate() {
        val compactJson = Json { encodeDefaults = false }
        val defaultFav = SyncedFavorite(channelId = "ch-1", updatedAtEpochMs = 100L, deleted = true)
        assertFalse(compactJson.encodeToString(defaultFav).contains("deletionPublishedAtEpochMs"))

        val publishedFav = defaultFav.copy(deletionPublishedAtEpochMs = 5_000L)
        val encoded = compactJson.encodeToString(publishedFav)
        assertTrue(encoded.contains("\"deletionPublishedAtEpochMs\":5000"))

        val local = UserSyncPayload(
            sourceKeys = mapOf("s_local" to "src-digest"),
            channelKeys = mapOf("ch_local" to "src-digest:ch-digest"),
        )
        val remote = UserSyncPayload(
            sourceKeys = mapOf("s_remote" to "src-digest"),
            channelKeys = mapOf("ch_remote" to "src-digest:ch-digest"),
            favorites = listOf(SyncedFavorite(channelId = "ch_remote", deleted = true, updatedAtEpochMs = 100L, deletionPublishedAtEpochMs = 5_000L)),
            watchProgress = listOf(SyncedWatchProgress(itemKey = "catchup:ch_remote:1", itemType = "catchup", itemId = "ch_remote:1", title = "T", positionMs = 0L, durationMs = 1L, updatedAtEpochMs = 100L, deleted = true, deletionPublishedAtEpochMs = 5_001L)),
            channelPrefs = listOf(SyncedChannelPref(channelId = "ch_remote", deleted = true, updatedAtEpochMs = 100L, deletionPublishedAtEpochMs = 5_002L)),
            groupPrefs = listOf(SyncedGroupPref(groupKey = "News", deleted = true, updatedAtEpochMs = 100L, deletionPublishedAtEpochMs = 5_003L)),
            vodWatchlist = listOf(VodWatchlistItem(itemKey = "iptv_movie:s_remote:xc_vod:s_remote:1", itemKind = "iptv_movie", itemId = "xc_vod:s_remote:1", sourceId = "s_remote", title = "M", deleted = true, updatedAtEpochMs = 100L, deletionPublishedAtEpochMs = 5_004L)),
            followedProgrammes = listOf(FollowedProgrammeRule(id = "f1", titleQuery = "Show", channelId = "ch_remote", deleted = true, updatedAtEpochMs = 100L, deletionPublishedAtEpochMs = 5_005L)),
        )
        val aligned = UserSyncIdentity.align(local, remote)
        assertEquals("ch_local", aligned.favorites.single().channelId)
        assertEquals(5_000L, aligned.favorites.single().deletionPublishedAtEpochMs)
        assertEquals(5_001L, aligned.watchProgress.single().deletionPublishedAtEpochMs)
        assertEquals(5_002L, aligned.channelPrefs.single().deletionPublishedAtEpochMs)
        assertEquals(5_003L, aligned.groupPrefs.single().deletionPublishedAtEpochMs)
        assertEquals(5_004L, aligned.vodWatchlist.single().deletionPublishedAtEpochMs)
        assertEquals(5_005L, aligned.followedProgrammes.single().deletionPublishedAtEpochMs)

        val tombstoneState = UserSyncTombstoneState(
            favoriteDeletionPublishedAt = mapOf("default|ch_local" to 5_000L),
            watchlistDeletionPublishedAt = mapOf("default|k" to 5_004L),
            followedDeletionPublishedAt = mapOf("default|f1" to 5_005L),
        )
        assertEquals(5_000L, tombstoneState.favoriteDeletionPublishedAt["default|ch_local"])
    }
}
