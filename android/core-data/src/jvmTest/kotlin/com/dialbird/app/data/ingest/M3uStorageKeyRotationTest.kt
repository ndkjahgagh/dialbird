package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class M3uStorageKeyRotationTest {
    private val oldSecrets = SourceSecrets(streamStorageKey = StreamFieldCipher.newKey())
    private val newSecrets = SourceSecrets(streamStorageKey = StreamFieldCipher.newKey())
    private val newCipher = StreamFieldCipher(newSecrets.streamStorageKey)

    private fun feed(path: String) = ChannelEntity(
        channelId = "candidate-$path", sourceId = "source", streamRef = "https://example.org/$path.ts",
        tvgId = "news", tvgIdLower = "news", title = "News", rawGroup = "Local",
    )

    private fun previous(path: String): StoredStreamIdentity {
        val row = M3uChannelStorage(emptyList(), oldSecrets).prepare(feed(path))
        return StoredStreamIdentity(row.channelId, row.streamRef, row.tvgId, row.title, row.rawGroup)
    }

    private fun host(name: String): ChannelEntity {
        val url = "https://$name.example.org/news.ts"
        return feed("news").copy(
            streamRef = url,
            channelId = SmartChannelMapper.makeDeterministicChannelId("source", url),
        )
    }

    private fun ChannelEntity.stored() = StoredStreamIdentity(channelId, streamRef, tvgId, title, rawGroup)

    @Test
    fun perUrlIdWinsOverSharedStableHashWhenHostsAreReordered() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val initial = M3uChannelStorage(emptyList(), oldSecrets)
            val a = initial.prepare(host("a"))
            val b = initial.prepare(host("b"))
            assertEquals(host("b").channelId, b.channelId)
            val storage = M3uChannelStorage(listOf(a.stored(), b.stored()), newSecrets)
            val dao = db.channelDao()
            dao.insertStagingBatch(listOf("b", "a").map { storage.prepareForStaging(host(it)).toStaging("stage") })
            db.runInWriteTransaction {
                storage.resolveStagedMoves(db, "stage")
                dao.commitStagingChannels("stage", "source")
            }
            for ((name, old) in listOf("a" to a, "b" to b)) {
                val row = requireNotNull(dao.getById(old.channelId))
                assertEquals(host(name).streamRef, newCipher.open(row.streamRef, allowLegacyPlaintext = false))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun sharedPathCannotTransferSavedIdToNewHostEvenWithSmartFiltering() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val old = M3uChannelStorage(emptyList(), oldSecrets).prepare(host("a"))
            val dao = db.channelDao()
            dao.insertBatch(listOf(old))
            db.favoriteDao().upsert(FavoriteChannelEntity(old.channelId, 1L))
            for (filtered in listOf(false, true)) {
                for (order in listOf(listOf("b", "a"), listOf("a", "b"))) {
                    val storage = M3uChannelStorage(listOf(old.stored()), newSecrets)
                    dao.deleteStagingBySource("stage")
                    for (name in order) {
                        if (filtered && name == "a") {
                            storage.preserveFilteredIds(host(name), null)
                        } else {
                            dao.insertStagingBatch(listOf(storage.prepareForStaging(host(name)).toStaging("stage")))
                        }
                    }
                    db.runInWriteTransaction {
                        assertEquals(setOf(old.channelId), storage.resolveStagedMoves(db, "stage"))
                        dao.commitStagingChannels("stage", "source")
                    }
                    assertEquals(null, dao.getById(old.channelId))
                    assertEquals(if (filtered) 1 else 2, dao.getBySource("source").size)
                    assertEquals(old.channelId, db.favoriteDao().getAllIdsAcrossProfiles().single())
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun unreferencedSharedIdIsRetiredInsteadOfAwardedByPlaylistOrder() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val old = M3uChannelStorage(emptyList(), oldSecrets).prepare(host("a"))
            val storage = M3uChannelStorage(listOf(old.stored()), newSecrets)
            val rows = listOf(host("b"), host("a"))
            val dao = db.channelDao()
            dao.insertStagingBatch(rows.map { storage.prepareForStaging(it).toStaging("stage") })
            db.runInWriteTransaction {
                storage.resolveStagedMoves(db, "stage")
                dao.commitStagingChannels("stage", "source")
            }
            assertEquals(rows.map { it.channelId }.toSet(), dao.getBySource("source").map { it.channelId }.toSet())
        } finally {
            db.close()
        }
    }

    @Test
    fun deterministicIdsSurviveKeyRotationWithReorderedDuplicateStations() {
        val a = previous("a")
        val b = previous("b")
        val storage = M3uChannelStorage(listOf(a, b), newSecrets)
        val second = storage.prepareForStaging(feed("b"))
        val first = storage.prepareForStaging(feed("a"))
        assertEquals(b.channelId, second.channelId)
        assertEquals(a.channelId, first.channelId)
        assertEquals(feed("a").streamRef, newCipher.open(first.streamRef, allowLegacyPlaintext = false))
        assertEquals(feed("b").streamRef, newCipher.open(second.streamRef, allowLegacyPlaintext = false))
    }

    @Test
    fun incomingSiblingCannotClaimUnreadableLegacyIdDuringStaging() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val old = previous("a").copy(channelId = "legacy")
        try {
            suspend fun refresh(vararg paths: String): List<ChannelEntity> {
                val storage = M3uChannelStorage(listOf(old), newSecrets)
                val dao = db.channelDao()
                dao.deleteStagingBySource("stage")
                val rows = paths.map { storage.prepareForStaging(feed(it)).toStaging("stage") }
                dao.insertStagingBatch(rows)
                db.runInWriteTransaction {
                    storage.resolveStagedMoves(db, "stage")
                    dao.commitStagingChannels("stage", "source")
                }
                return dao.getBySource("source")
            }
            val unique = refresh("a").single()
            assertEquals(old.channelId, unique.channelId)
            assertEquals(feed("a").streamRef, newCipher.open(unique.streamRef, allowLegacyPlaintext = false))
            val ambiguous = refresh("b", "a")
            assertEquals(2, ambiguous.size)
            ambiguous.forEach { assertNotEquals(old.channelId, it.channelId) }
            db.favoriteDao().upsert(FavoriteChannelEntity(old.channelId, 1L))
            refresh("a", "b").forEach { assertNotEquals(old.channelId, it.channelId) }
            assertEquals(old.channelId, db.favoriteDao().getAllIdsAcrossProfiles().single())
            assertEquals(old.channelId, refresh("a").single().channelId)
        } finally {
            db.close()
        }
    }
}
