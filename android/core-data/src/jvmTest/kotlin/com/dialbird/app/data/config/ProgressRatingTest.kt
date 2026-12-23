package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rating saved with a watch position: which rows it hides, and how it travels between devices. */
class ProgressRatingTest {
    private val channel = ChannelEntity(channelId = "ch1", sourceId = "s1", streamRef = "ref", title = "One", bucket = "News")
    private val locked = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG")

    private fun row(id: String, rating: String, type: String = "catchup", positionMs: Long = 60_000L, updatedMs: Long = 1_000L) =
        PlaybackProgressEntity(
            itemKey = PlaybackProgressEntity.buildKey(type, id),
            itemType = type,
            itemId = id,
            title = "Title $id",
            channelId = "ch1",
            positionMs = positionMs,
            durationMs = 3_600_000L,
            updatedAtEpochMs = updatedMs,
            contentRating = rating,
        )

    private fun visible(rows: List<PlaybackProgressEntity>, rules: ParentRules, forLauncher: Boolean = false) =
        ParentalGate.filterContinueWatching(
            items = rows,
            rules = rules,
            recordings = emptyList(),
            allEnabledChannels = listOf(channel),
            pruneMissingTargets = forLauncher,
            excludeIptvVod = forLauncher,
        ).map { it.itemId }

    @Test
    fun catchupOverTheLimitIsHiddenOnlyWhileLocked() {
        val rows = listOf(row("ch1:1", "TV-MA"), row("ch1:2", "TV-PG"), row("ch1:3", ""), row("ch1:4", "made-up"))
        assertEquals(listOf("ch1:2", "ch1:3"), visible(rows, locked))
        val unlocked = locked.copy(unlocked = true)
        assertEquals(listOf("ch1:1", "ch1:2", "ch1:3", "ch1:4"), visible(rows, unlocked))
        // The Android TV launcher is a shared screen, so it stays filtered while the app is unlocked.
        assertEquals(listOf("ch1:2", "ch1:3"), visible(rows, ParentalGate.forExternalLauncher(unlocked), forLauncher = true))
    }

    @Test
    fun vodFlaggedAsAdultIsHiddenByBlockAdultWithoutAMaximumRating() {
        val rows = listOf(row("m1", ParentalGate.ADULT_RATING, type = "iptv_vod"), row("m2", "R", type = "iptv_vod"), row("m3", "", type = "iptv_vod"))
        assertEquals(listOf("m2", "m3"), visible(rows, ParentRules(enabled = true, unlocked = false, blockAdult = true)))
        assertEquals(emptyList(), visible(rows, locked))
    }

    private fun payload(rows: List<SyncedWatchProgress>, atMs: Long, device: String) =
        UserSyncPayload(exportedAtEpochMs = atMs, deviceId = device, watchProgress = rows)

    private fun synced(rating: String, positionMs: Long, updatedMs: Long) = SyncedWatchProgress(
        itemKey = "catchup:ch1:1", itemType = "catchup", itemId = "ch1:1", title = "Late Film", channelId = "ch1",
        positionMs = positionMs, durationMs = 3_600_000L, updatedAtEpochMs = updatedMs, contentRating = rating,
    )

    @Test
    fun payloadsWithoutARatingStillDecodeAndBlankRatingsAreNotSent() {
        val json = UserSyncRepository.syncPayloadJson
        val wire = json.encodeToString(payload(listOf(synced("", 60_000L, 1_000L)), 2_000L, "a"))
        assertFalse("contentRating" in wire)
        assertEquals("", json.decodeFromString<UserSyncPayload>(wire).watchProgress.single().contentRating)
        val rated = json.encodeToString(payload(listOf(synced("TV-MA", 60_000L, 1_000L)), 2_000L, "a"))
        assertEquals("TV-MA", json.decodeFromString<UserSyncPayload>(rated).watchProgress.single().contentRating)
    }

    @Test
    fun newerPositionFromADeviceWithoutRatingsKeepsTheKnownOne() {
        val rated = payload(listOf(synced("TV-MA", 60_000L, 1_000L)), 2_000L, "a")
        val older = payload(listOf(synced("", 90_000L, 1_500L)), 2_500L, "b")
        for (merged in listOf(UserSyncRepository.mergeSyncPayloads(rated, older), UserSyncRepository.mergeSyncPayloads(older, rated))) {
            val row = merged.watchProgress.single()
            assertEquals(90_000L, row.positionMs)
            assertEquals("TV-MA", row.contentRating)
        }
    }

    @Test
    fun sameTimestampSettlesOnOneRatingInEitherDirection() {
        val a = payload(listOf(synced("TV-14", 60_000L, 1_000L)), 2_000L, "a")
        val b = payload(listOf(synced("TV-MA", 60_000L, 1_000L)), 2_000L, "b")
        assertEquals(
            UserSyncRepository.mergeSyncPayloads(a, b).watchProgress.single().contentRating,
            UserSyncRepository.mergeSyncPayloads(b, a).watchProgress.single().contentRating,
        )
    }

    @Test
    fun ratingFoundDuringASyncSurvivesTheMergedPayload() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), InMemorySecretStore())
            val dao = db.playbackProgressDao()
            dao.upsert(row("ch1:1", ""))
            dao.upsert(row("ch1:2", "TV-14"))
            val snapshot = repo.exportLocalPayload("a", 2_000L)
            assertEquals(setOf("", "TV-14"), snapshot.watchProgress.map { it.contentRating }.toSet())
            dao.fillContentRating("catchup:ch1:1", "TV-MA")
            repo.applyMergedPayload(snapshot, snapshot, 2_000L)
            assertEquals(mapOf("ch1:1" to "TV-MA", "ch1:2" to "TV-14"), dao.getAll().associate { it.itemId to it.contentRating })
            assertTrue(dao.getAll().all { it.positionMs == 60_000L })
        } finally {
            db.close()
        }
    }
}
