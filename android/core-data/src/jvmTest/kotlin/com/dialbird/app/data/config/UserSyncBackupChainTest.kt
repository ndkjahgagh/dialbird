package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.ChannelIdRemapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Test

class UserSyncBackupChainTest {
    private val chain = """["alt1","alt2"]"""
    private val original = ChannelPrefEntity("station", customTitle = "Local", backupChannelId = "alt1",
        backupChannelIdsJson = chain)

    private fun withStation(test: suspend (DialbirdDatabase, UserSyncRepository, UserSyncPayload) -> Unit) = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), InMemorySecretStore())
            db.channelPrefDao().upsert(original)
            val exported = repo.exportLocalPayload("fixture", 10000L)
            val json = UserSyncRepository.syncPayloadJson
            test(db, repo, json.decodeFromString<UserSyncPayload>(json.encodeToString(exported)))
        } finally {
            db.close()
        }
    }

    @Test fun backupChainSurvivesSyncAndRestoresToEmptyDestination() = withStation { db, repo, snapshot ->
        assertEquals(listOf("alt1", "alt2"), snapshot.channelPrefs.single().backupChannelIds)
        repo.applyMergedPayload(snapshot, preSyncLocal = snapshot, snapshotTimestampMs = 10000L)
        assertEquals(original, db.channelPrefDao().getAll().single())
        db.channelPrefDao().deleteByIds(listOf("station"))
        repo.applyMergedPayload(snapshot)
        assertEquals(original, db.channelPrefDao().getAll().single())
    }

    @Test fun olderPeerTitleEditPreservesOrderAndExplicitEmptyListClearsIt() = withStation { db, repo, snapshot ->
        val newer = snapshot.channelPrefs.single().copy(
            customTitle = "Remote", updatedAtEpochMs = 11000L, backupChannelIds = null,
        )
        val remote = snapshot.copy(channelPrefs = listOf(newer))
        val merged = UserSyncRepository.mergeSyncPayloads(snapshot, remote)
        assertEquals(listOf("alt1", "alt2"), merged.channelPrefs.single().backupChannelIds)
        assertEquals(merged.channelPrefs, UserSyncRepository.mergeSyncPayloads(remote, snapshot).channelPrefs)
        repo.applyMergedPayload(merged, snapshot, 10000L)
        assertEquals(original.copy(customTitle = "Remote"), db.channelPrefDao().getAll().single())
        val clear = newer.copy(backupChannelId = null, backupChannelIds = emptyList(), updatedAtEpochMs = 12000L)
        repo.applyMergedPayload(remote.copy(channelPrefs = listOf(clear)))
        assertEquals("[]", db.channelPrefDao().getAll().single().backupChannelIdsJson)
    }

    @Test fun localReorderDuringNetworkRequestSurvivesApply() = withStation { db, repo, snapshot ->
        val edited = original.copy(backupChannelIdsJson = """["alt2","alt1"]""")
        db.channelPrefDao().upsert(edited)
        repo.applyMergedPayload(snapshot, snapshot, 10000L)
        assertEquals(edited, db.channelPrefDao().getAll().single())
    }

    @Test fun untrackedPreferenceTiesPreserveFullChainInEitherOrder() = withStation { _, _, full ->
        val single = full.copy(channelPrefs = listOf(full.channelPrefs.single().copy(backupChannelIds = emptyList())))
        assertEquals(full.channelPrefs, UserSyncRepository.mergeSyncPayloads(single, full).channelPrefs)
        assertEquals(full.channelPrefs, UserSyncRepository.mergeSyncPayloads(full, single).channelPrefs)
    }

    @Test fun remappingAndExplicitEditsRespectTheWholeChain() = withStation { db, _, _ ->
        assertEquals(setOf("station", "alt1", "alt2"), ChannelIdRemapper.collectUserReferencedIds(db))
        ChannelIdRemapper.remapChannelIdsLocked(db, mapOf("alt2" to "replacement"))
        val pref = db.channelPrefDao().getAll().single()
        assertEquals(listOf("alt1", "replacement"), pref.effectiveBackupChannelIds())
        assertEquals(listOf("alt3", "replacement"), pref.withPrimaryBackup("alt3").effectiveBackupChannelIds())
        assertEquals(emptyList<String>(), pref.withPrimaryBackup(null).effectiveBackupChannelIds())
    }
}
