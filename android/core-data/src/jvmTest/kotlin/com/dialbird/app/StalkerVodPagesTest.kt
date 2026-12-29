package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StalkerVodPagesTest {
    @Test
    fun rawPagingPinnedRowsRepeatedPagesAndIdlessEpisodeSeasons() = runBlocking {
        val source = PlaylistSourceEntity(
            id = "stalker-pages-fixture", name = "Test portal", sourceType = SourceType.STALKER.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
        )
        val secrets = SourceSecrets(portalUrl = "https://portal.example.com/portal.php", portalMac = "00:1A:79:11:22:33")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val page = req.url.queryParameter("p")?.toInt() ?: 1
            val body = when (req.url.queryParameter("action")) {
                "handshake" -> """{"js":{"token":"fixture"}}"""
                "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                "get_categories" -> """{"js":[{"id":"ok","title":"Shows","censored":"0"},{"id":"cycle","title":"Shows","censored":"1"}]}"""
                "get_ordered_list" -> if (req.url.queryParameter("movie_id") != null) {
                    val season = page + 1
                    val first = if (page == 1) 1 else 4
                    """{"js":{"total_items":4,"data":[
                       {"name":"Pilot","season_number":$season,"cmd":"cmd-$season-a","series_number":$first},
                       {"season_number":$season,"cmd":"cmd-$season-b"}]}}"""
                } else {
                    val cycling = req.url.queryParameter("category") == "cycle"
                    val ids = when (page) {
                        1 -> (1..10).toList()
                        2 -> listOf(1) + (11..19).toList()
                        else -> if (cycling) (1..10).toList() else (20..24).toList()
                    }
                    val rows = ids.joinToString(",") { id ->
                        """{"id":"$id","name":"Series $id","is_series":"1"}"""
                    }
                    """{"js":{"total_items":25,"data":[$rows]}}"""
                }
                else -> error("Unexpected portal action")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = IptvVodRepository(IptvHttpClient(client))
        suspend fun fetch(page: Int, category: String = "ok") = repo.getItemsAsync(
            source, secrets, VodKind.SERIES, category, "Shows", page, globalDefaultUserAgent = "DialbirdTest/1.0",
        )
        try {
            val first = fetch(1)
            val second = fetch(2)
            val last = fetch(3)
            assertTrue(first.hasMore)
            assertTrue(second.hasMore)
            assertEquals(10, second.items.size)
            assertEquals(25L, last.rowsConsumed)
            assertEquals(5, last.items.size)
            assertFalse(last.hasMore)
            assertFalse(last.truncated)
            assertTrue(fetch(1, "cycle").items.all { it.isAdult })
            assertTrue(first.items.none { it.isAdult })
            fetch(2, "cycle")
            val cycle = fetch(3, "cycle")
            assertTrue(cycle.truncated)
            assertTrue(cycle.items.isEmpty())
            assertFalse(cycle.hasMore)

            val detail = repo.getDetailAsync(source, secrets, first.items.first(), "DialbirdTest/1.0")
            assertEquals(listOf(1, 2), detail.seasons.getValue(2).map { it.episodeNumber })
            assertEquals(listOf(4, 5), detail.seasons.getValue(3).map { it.episodeNumber })
            assertEquals(listOf("4", ""), detail.seasons.getValue(3).map { it.stalkerSeriesNum })
            assertEquals("cmd-3-b", detail.seasons.getValue(3).last().stalkerCmd)
        } finally {
            repo.clearSource(source.id)
        }
    }

    @Test
    fun p05_02_vodCategoriesPreserveCensoredFlagAsAdult() = runBlocking {
        val source = PlaylistSourceEntity(
            id = "stalker-censored-fixture", name = "Test portal", sourceType = SourceType.STALKER.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name, enabled = true,
        )
        val secrets = SourceSecrets(portalUrl = "https://portal.example.com/portal.php", portalMac = "00:1A:79:11:22:34")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when (req.url.queryParameter("action")) {
                "handshake" -> """{"js":{"token":"fixture"}}"""
                "get_profile" -> """{"js":{"id":"1","blocked":"0"}}"""
                "get_categories" -> """{"js":[
                    {"id":"10","title":"Drama","censored":"0"},
                    {"id":"20","title":"Late Night","censored":"1"}
                ]}"""
                else -> error("Unexpected portal action: ${req.url.queryParameter("action")}")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = IptvVodRepository(IptvHttpClient(client))
        try {
            val cats = repo.getCategoriesAsync(source, secrets, VodKind.MOVIE, globalDefaultUserAgent = "DialbirdTest/1.0")
            assertEquals(2, cats.size)
            assertFalse(cats.first { it.id == "10" }.isAdult)
            assertTrue(cats.first { it.id == "20" }.isAdult)
        } finally {
            repo.clearSource(source.id)
        }
    }
}
