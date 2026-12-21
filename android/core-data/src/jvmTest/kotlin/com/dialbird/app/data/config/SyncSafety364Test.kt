package com.dialbird.app.data.config

import kotlin.test.*

class SyncSafety364Test {
    @Test fun largeMultibytePayloadRejectedBeforeCompression() {
        val text = "界".repeat(ConfigBackupCodec.MAX_DECOMPRESSED_SYNC_JSON_BYTES / 3 + 1)
        assertFailsWith<BackupValidationException> { ConfigBackupCodec.encryptCompressedBackupJson(text, "fixture-passphrase") }
    }

    @Test fun bothMergeOrdersChooseSameLegacyNameAndHonorDeletion() {
        val a = SyncedChannelPref("channel", customTitle = "Alpha", updatedAtEpochMs = 1)
        val b = a.copy(customTitle = "Beta")
        fun merge(x: SyncedChannelPref, y: SyncedChannelPref) = UserSyncRepository.mergeSyncPayloads(
            UserSyncPayload(channelPrefs = listOf(x)), UserSyncPayload(channelPrefs = listOf(y)),
        ).channelPrefs.single()
        assertEquals(merge(a,b), merge(b,a))
        assertTrue(merge(a,b.copy(deleted = true)).deleted)
    }

    @Test fun deletionWithLaterClockDoesNotUndoReaddAndAliasesMerge() {
        val p = InMemoryPreferencesStore()
        val row = VodWatchlistItem(itemKey = "jellyfin_movie:jellyfin:42", itemKind = "jellyfin_movie",
            itemId = "42", sourceId = "jellyfin", title = "Example", deleted = true, updatedAtEpochMs = 300000)
        UxPreferencesStore.replaceVodWatchlistAll(p, listOf(row))
        val key = "jellyfin:jellyfin:42"
        val (_, saved) = UxPreferencesStore.toggleVodWatchlistItem(p, row.profileId,
            row.copy(itemKey = key, itemKind = "JELLYFIN", deleted = false, updatedAtEpochMs = 0), key, nowMs = 1)
        assertEquals(300001L, saved.single().updatedAtEpochMs)
        val merged = UserSyncRepository.mergeSyncPayloads(UserSyncPayload(vodWatchlist = saved), UserSyncPayload(vodWatchlist = listOf(row)))
        assertEquals(saved.single(), merged.vodWatchlist.single())
        assertEquals("iptv_series", watchlistKind("SERIES", "s"))
    }

    @Test fun clearingSpeedTestsRetainsOnlyLaterReadingsInBothDirections() {
        val old = SpeedTestHistoryEntry("old", 50)
        val newer = SpeedTestHistoryEntry("new", 51)
        val a = UserSyncPayload(speedTestHistory = listOf(old, newer))
        val b = UserSyncPayload(speedTestClearedAtEpochMs = 50)
        for ((x,y) in listOf(a to b, b to a)) {
            val merged = UserSyncRepository.mergeSyncPayloads(x,y)
            assertEquals(listOf(newer), merged.speedTestHistory)
            val p = InMemoryPreferencesStore()
            UxPreferencesStore.appendSpeedTestHistory(p, old)
            UxPreferencesStore.mergeSpeedTests(p, merged.speedTestHistory, merged.speedTestClearedAtEpochMs)
            UxPreferencesStore.mergeSpeedTests(p, listOf(old), 0)
            assertEquals(listOf(newer), UxPreferencesStore.readSpeedTestHistory(p))
        }
    }
}
