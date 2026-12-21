package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.toStaging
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
        } finally {
            db.close()
        }
    }
}
