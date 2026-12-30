package com.dialbird.app.recording
import com.dialbird.app.data.db.*
import com.dialbird.app.data.config.*
import com.dialbird.app.data.ingest.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class AuditDvrCasesDelete {
    @Test fun deletingM3uSourceClearsItsProgress() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val source = PlaylistSourceEntity("src","Mine","M3U_PLAYLIST","RAW")
            db.playlistSourceDao().upsert(source)
            val repo=SyncRepository(db,InMemorySecretStore())
            val item = M3uStreamParser.parseVodOnDemand("#EXTM3U\n#EXTINF:3600,My film\nhttps://provider.invalid/sample.mp4\n",UrlRedactionContext("src")).moviesByCategory.values.single().single()
            val key = PlaybackProgressEntity.buildKey("iptv_vod",item.id)
            db.playbackProgressDao().upsert(PlaybackProgressEntity(key,"iptv_vod",item.id,item.title,item.categoryName,60000L,3600000L,System.currentTimeMillis()))
            val removed = mutableListOf<String>()
            val other = M3uStreamParser.parseVodOnDemand("#EXTM3U\n#EXTINF:3600,My film\nhttps://provider.invalid/sample.mp4\n",UrlRedactionContext("src2")).moviesByCategory.values.single().single()
            val otherKey = PlaybackProgressEntity.buildKey("iptv_vod", other.id)
            assertEquals(PlaybackProgressEntity.buildKey("iptv_vod", item.id.substringBefore(':')), key)
            val movie = db.playbackProgressDao().getByKey(key)!!
            db.playbackProgressDao().upsert(movie.copy(profileId = "sibling"))
            db.playbackProgressDao().upsert(movie.copy(itemId = other.id, itemKey = otherKey))
            repo.deleteSource("src") { rows -> removed += rows.map { it.itemId } }
            assertEquals(listOf(item.id, item.id), removed)
            assertNotNull(db.playbackProgressDao().getByKey(otherKey))
            assertNull(db.playlistSourceDao().getById("src"))
            assertNull(db.playbackProgressDao().getByKey(key), "Removed records were $removed")
        } finally {db.close()}
    }
}
