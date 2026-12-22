package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class UserSyncIdentityTest {
    private class Device(val id: String) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val secrets = InMemorySecretStore()
        val repo = UserSyncRepository(db, InMemoryPreferencesStore(), secrets)
        fun channel(n: Int) = SmartChannelMapper.makeDeterministicChannelId(id, "xtream:live:$n.ts")
        suspend fun setup(account: String = "fixture_user", duplicate: Boolean = false) {
            val url = if (id == "a") "https://TEST.invalid:443/" else "https://test.invalid"
            val auth = SourceSecrets(xtreamBaseUrl = url, xtreamUsername = account, xtreamPassword = "fixture_password")
            val row = PlaylistSourceEntity(id, id, "XTREAM", "CURATED_PASSTHROUGH")
            db.playlistSourceDao().upsert(row)
            secrets.setSecrets(id, auth)
            if (duplicate) {
                db.playlistSourceDao().upsert(row.copy(id = "other"))
                secrets.setSecrets("other", auth)
            }
            db.channelDao().insertBatch((1..3).map {
                val ext = if (id == "a") "ts" else "m3u8"
                ChannelEntity(channel(it), id, "xtream:live:$it.$ext", title = "Identical title")
            })
        }
        suspend fun send(): UserSyncPayload {
            db.favoriteDao().upsert(FavoriteChannelEntity(channel(1), addedEpochSec = 1))
            db.channelPrefDao().upsert(ChannelPrefEntity(channel(1), customTitle = "Mine",
                backupChannelId = channel(2), backupChannelIdsJson = """["${channel(2)}","${channel(3)}"]"""))
            for ((kind, key) in listOf("catchup" to "${channel(1)}:1001", "iptv_vod" to "xc_vod:$id:201")) {
                db.playbackProgressDao().upsert(PlaybackProgressEntity("$kind:$key", kind, key, "News",
                    if (kind == "catchup") channel(1) else null, 40_000, 200_000, 2000))
            }
            return repo.exportLocalPayload(id, 3000)
        }
        suspend fun receive(payload: UserSyncPayload) {
            val snapshot = repo.exportLocalPayload(id, 4000)
            repo.applyMergedPayload(UserSyncRepository.mergeSyncPayloads(snapshot, payload), snapshot, 4000)
        }
    }

    @Test fun independentInstallsTranslatePreferencesProgressAndTombstones() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            a.setup()
            b.setup()
            val json = UserSyncRepository.syncPayloadJson
            val wire = json.encodeToString(a.send())
            assertFalse(wire.contains("test.invalid", ignoreCase = true))
            assertFalse(wire.contains("fixture_"))
            assertFalse(wire.contains("xtream:live"))
            b.receive(json.decodeFromString<UserSyncPayload>(wire))
            assertEquals(b.channel(1), b.db.favoriteDao().getAll().single().channelId)
            assertEquals(listOf(b.channel(2), b.channel(3)),
                b.db.channelPrefDao().getById(b.channel(1))?.effectiveBackupChannelIds())
            assertEquals(setOf("catchup:${b.channel(1)}:1001", "iptv_vod:xc_vod:b:201"),
                b.db.playbackProgressDao().getAll().map { it.itemKey }.toSet())
            val back = b.repo.exportLocalPayload("b", 5000)
            val deleted = back.copy(favorites = back.favorites.map { it.copy(deleted = true, updatedAtEpochMs = 4900) })
            a.receive(deleted)
            assertTrue(a.db.favoriteDao().getAll().isEmpty())
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun sameTitlesOnDifferentOrAmbiguousAccountsAreNeverAssigned() = runBlocking {
        val a = Device("a")
        try {
            a.setup()
            val wire = a.send()
            for (duplicate in listOf(false, true)) {
                val b = Device("b")
                try {
                    b.setup(if (duplicate) "fixture_user" else "other_account", duplicate)
                    b.receive(wire)
                    assertTrue(b.db.favoriteDao().getAll().isEmpty())
                    assertTrue(b.db.channelPrefDao().getAll().isEmpty())
                    assertTrue(b.db.playbackProgressDao().getAll().isEmpty())
                } finally {
                    b.db.close()
                }
            }
        } finally {
            a.db.close()
        }
    }
}
