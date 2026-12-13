package com.dialbird.app

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.fetchWatchHistory
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlexWatchHistoryTest {
    private val movies = PlexLibrarySection("1", "Films", "movie")
    private val shows = PlexLibrarySection("2", "Television", "show")
    private val base = "https://203-0-113-20.abc.plex.direct:32400"

    @Test
    fun damagedHomeRefreshDoesNotEraseCachedRowsButAValidEmptyResponseCan() = runBlocking {
        val responses = ArrayDeque(listOf(
            """{"MediaContainer":{"Hub":[{"hubIdentifier":"home.ondeck","title":"On Deck",
                "Metadata":[{"ratingKey":"1","type":"episode","title":"Next"}]}]}}""",
            """{"MediaContainer":""",
            """{"error":"Service unavailable"}""",
            """{"MediaContainer":{"size":0}}""",
        ))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(responses.removeFirst().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = PlexClient(IptvHttpClient(http))
        suspend fun load(force: Boolean) = client.fetchHomeHubs(base, "scoped-token", "client", forceRefresh = force)
        val first = load(true)
        assertEquals("home.ondeck", first.single().hubIdentifier)
        repeat(2) {
            assertFailsWith<java.io.IOException> { load(true) }
            assertEquals(first, load(false))
        }
        assertTrue(load(true).isEmpty())
        assertTrue(load(false).isEmpty())
        assertTrue(responses.isEmpty())
    }

    private fun metadata(vararg items: String) =
        """{"MediaContainer":{"Metadata":[${items.joinToString(",")}]}}"""

    private fun item(id: String, type: String, at: Int, count: Int = 1, section: String = "") =
        """{"ratingKey":"$id","type":"$type","title":"Title $id","lastViewedAt":$at,
            "viewCount":$count,"librarySectionID":"$section"}"""

    // A null body simulates an unavailable section. No interceptor calls proceed().
    private suspend fun fetch(vararg responses: Pair<PlexLibrarySection, String?>): List<PlexMediaItem> {
        val paths = responses.associateBy { "/library/sections/${it.first.key}/all" }
        val requests = CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val body = paths[request.url.encodedPath]?.second
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 503 else 200).message(if (body == null) "Unavailable" else "OK")
                .body(body.orEmpty().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val items = PlexClient(IptvHttpClient(http)).fetchWatchHistory(
            base, "scoped-token", "test-client", responses.map { it.first },
        )

        val eligible = paths.filterValues { it.first.key.isNotBlank() && it.first.type in setOf("movie", "show") }
        assertEquals(eligible.keys.sorted(), requests.map { it.url.encodedPath }.sorted())
        for (request in requests) {
            val section = eligible.getValue(request.url.encodedPath).first
            val type = if (section.type == "show") "4" else "1"
            assertEquals("GET", request.method)
            assertEquals("scoped-token", request.header("X-Plex-Token"))
            assertEquals("test-client", request.header("X-Plex-Client-Identifier"))
            assertEquals(
                "$base/library/sections/${section.key}/all?X-Plex-Container-Start=0&X-Plex-Container-Size=24" +
                    "&sort=lastViewedAt%3Adesc&type=$type",
                request.url.toString(),
            )
        }
        return items
    }

    @Test
    fun requestsOnlyProfileScopedMovieAndEpisodeHistoryAndRestoresSectionMetadata() = runBlocking {
        val result = fetch(
            movies to metadata(item("film", "movie", 200, section = "1")),
            movies to metadata(item("film", "movie", 200, section = "1")),
            shows to metadata(
                """{"ratingKey":"310","type":"episode","title":"Pilot","grandparentRatingKey":"33",
                    "parentIndex":3,"index":10,"viewCount":1,"lastViewedAt":300}""",
                item("304", "episode", 100),
            ),
            PlexLibrarySection("", "Missing ID", "movie") to null,
            PlexLibrarySection("3", "Audio", "artist") to null,
            PlexLibrarySection("4", "Games", "game") to null,
        )
        assertEquals(listOf("310", "film", "304"), result.map { it.ratingKey })
        assertEquals(listOf("2", "1", "2"), result.map { it.librarySectionId })
        assertEquals(listOf("Television", "Films", "Television"), result.map { it.librarySectionTitle })
        assertEquals("33", result.first().grandparentRatingKey)
        assertEquals(10, result.first().index)
    }

    @Test
    fun rejectsMalformedUnplayedWrongTypeAndMismatchedSectionItems() = runBlocking {
        val result = fetch(
            shows to metadata(
                item("movie-in-tv", "movie", 500),
                item("show", "show", 490),
                item("wrong-section", "episode", 480, section = "99"),
                item("unplayed", "episode", 470, count = 0),
                item("undated", "episode", 0),
                item("negative", "episode", -1),
                """{"ratingKey":"bad","title":"Bad","type":"episode","viewCount":1,"lastViewedAt":"unknown"}""",
                """{"title":"No key","type":"episode","viewCount":1,"lastViewedAt":450}""",
                "null",
                item("valid", "episode", 100, section = "2"),
            ),
            movies to metadata(item("episode-in-films", "episode", 460)),
        )
        assertEquals(listOf("valid"), result.map { it.ratingKey })
    }

    @Test
    fun failedAndMalformedSectionsDoNotRemoveOtherHistory() = runBlocking {
        val result = fetch(
            movies to null,
            PlexLibrarySection("3", "Unavailable", "movie") to """{"MediaContainer":""",
            shows to metadata(item("ok", "episode", 100)),
        )
        assertEquals("ok", result.single().ratingKey)
        assertTrue(fetch().isEmpty())
    }

    @Test
    fun keepsTheNewestOccurrenceAndCapsTheCombinedHistoryAtTwentyFour() = runBlocking {
        val films = (32 downTo 2 step 2).map { item("film-$it", "movie", it) }
        val episodes = (31 downTo 1 step 2).map { item("episode-$it", "episode", it) }
        val result = fetch(
            movies to metadata(*(listOf(item("film-32", "movie", 19)) + films).toTypedArray()),
            shows to metadata(*episodes.toTypedArray()),
        )
        assertEquals((32L downTo 9L).toList(), result.map { it.lastViewedAt })
        assertEquals(24, result.map { it.ratingKey }.distinct().size)
    }
}
