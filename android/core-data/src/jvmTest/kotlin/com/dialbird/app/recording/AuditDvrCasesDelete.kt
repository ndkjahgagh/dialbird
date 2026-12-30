package com.dialbird.app.recording
import com.dialbird.app.data.db.*
import com.dialbird.app.data.config.*
import com.dialbird.app.data.ingest.*
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class AuditDvrCasesDelete {
    @Test fun m3uOwnershipPreservesOfflineAndWatchlistIds() = runBlocking {
        val catalog = M3uStreamParser.parseVodOnDemand(
            """
                #EXTM3U
                #EXTINF:2700 group-title="Series",Show S01E02
                https://provider.invalid/show.mp4
                #EXTINF:3600 group-title="Movies",My film
                https://provider.invalid/movie.mp4
            """.trimIndent(),
            UrlRedactionContext("source"),
        )
        val episode = catalog.seriesEpisodesById.values.single().values.single().single()
        val movie = catalog.moviesByCategory.values.single().single()
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.playbackProgressDao()
            for ((id, savedId) in listOf(movie.id to movie.savedItemId, episode.id to episode.savedItemId)) {
                assertNotEquals(id, savedId)
                assertEquals(savedId, id.substringBefore(':'))
                val key = PlaybackProgressEntity.buildKey("iptv_vod", id)
                assertEquals(PlaybackProgressEntity.buildKey("iptv_vod", savedId), key)
                dao.upsert(PlaybackProgressEntity(key, "iptv_vod", id, "Title", "Movies", 60_000L, 120_000L, 100L))
            }
            assertEquals(setOf(movie.id, episode.id), dao.progressForSource("source").map { it.itemId }.toSet())
            assertTrue(dao.progressForSource("other").isEmpty())
            dao.deleteForSource("source")
            assertTrue(dao.progressForSource("source").isEmpty())
            assertEquals("vod:m3u_ep_custom:24", PlaybackProgressEntity.buildKey("vod", "m3u_ep_custom:24"))
        } finally { db.close() }
    }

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
