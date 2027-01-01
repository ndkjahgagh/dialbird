package com.dialbird.app

import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorChannelBatchRequest
import com.dialbird.app.data.config.EditorChannelPatch
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class LanBackupAndDirectoryTest {
    @Test
    fun primaryEditUndoRestoresAllSlotsButDoesNotOverwriteAConcurrentEdit() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val handler = store.lanEditor.buildHandler()
        val dao = db.channelPrefDao()
        val before = listOf("A", "B", "C")
        val original = ChannelPrefEntity("main").withBackupChain(before)
        dao.upsert(original)
        suspend fun patch(p: EditorChannelPatch) =
            handler.handlePatchChannels(Json.encodeToString(EditorChannelBatchRequest(listOf(p))))
        for (id in listOf("", "B")) {
            val (status, body) = patch(EditorChannelPatch("main", backupChannelId = id))
            assertEquals(200, status)
            val undo = checkNotNull(Json.decodeFromString<EditorApplyResult>(body).backupUndo)
            val expected = if (id.isEmpty()) emptyList() else listOf("B", "C")
            assertEquals(expected, dao.getById("main")!!.effectiveBackupChannelIds())
            val restore = EditorChannelPatch("main", backupChannelId = "A", backupUndo = undo)
            val request = Json.encodeToString(EditorChannelBatchRequest(listOf(restore)))
            assertEquals(400, store.lanEditor.buildHandler().handlePatchChannels(request).first)
            assertEquals(400, patch(restore.copy(backupChannelId = "forged")).first)
            dao.upsert(original.withBackupChain(listOf("D")))
            assertEquals(400, patch(restore).first)
            assertEquals(listOf("D"), dao.getById("main")!!.effectiveBackupChannelIds())
            dao.upsert(original.withBackupChain(expected))
            assertEquals(200, patch(restore).first)
            assertEquals(before, dao.getById("main")!!.effectiveBackupChannelIds())
            dao.upsert(original.withBackupChain(expected))
            assertEquals(400, patch(restore).first)
            dao.upsert(original)
        }
        assertEquals(200, patch(EditorChannelPatch("main", customTitle = "Local")).first)
        assertEquals(before, dao.getById("main")!!.effectiveBackupChannelIds())
    }

    @Test
    fun directorySearchMergesNumberCustomFieldsAndIndexedHits() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        db.playlistSourceDao().upsert(PlaylistSourceEntity("src", "Provider", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
        val first = ChannelEntity("ch1", "src", "https://example.invalid/1", title = "Raw", channelNumber = 402)
        val second = ChannelEntity("ch2", "src", "https://example.invalid/2", title = "Hometown Team")
        db.channelDao().insertBatch(listOf(first, second))
        db.channelPrefDao().upsert(ChannelPrefEntity("ch1", customTitle = "Hometown Sports", customGroup = "Local Favorites"))
        store.catalogProjection.reloadCatalogFromDb(force = true)
        suspend fun hits(q: String): Set<String> {
            store.setDirectorySearchQuery(q)
            return withTimeout(5_000L) {
                store.uiState.first { it.directorySearchQuery == q && it.ftsSearchChannelIds != null }.ftsSearchChannelIds!!
            }
        }
        assertEquals(setOf("ch1", "ch2"), hits("hometown"))
        assertEquals(setOf("ch1"), hits("local favorites"))
        assertEquals(setOf("ch1"), hits("402"))
    }
}
