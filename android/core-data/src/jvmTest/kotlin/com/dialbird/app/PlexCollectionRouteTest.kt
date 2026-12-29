package com.dialbird.app

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexCollectionRoute
import com.dialbird.app.plex.PlexConnectionEndpoint
import com.dialbird.app.plex.PlexResourceServer
import com.dialbird.app.plex.choosePlexServer
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PlexCollectionRouteTest {
    @Test
    fun backRestoresOriginAndNoServerPathCanBeInjected() {
        val route = PlexCollectionRoute
        val index = route.index("7")
        val member = route.members(index, "101")
        assertEquals("7", route.section(member))
        assertEquals(index, route.parent(member))
        assertEquals("7", route.parent(index))
        assertNull(route.parent(route.members(null, "101")))
        assertNull(route.members(index, "/../settings"))
        assertNull(route.members(index, "1?token=bad"))
        assertFailsWith<IllegalArgumentException> { route.index("../12") }
    }

    @Test
    fun collectionPagingUsesLocalIdsAndNeverFollowsResponseUrls() = runBlocking {
        val base = "https://203-0-113-20.abc.plex.direct:32400"
        val paths = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            paths.add(url.encodedPath)
            assertEquals("60", url.queryParameter("X-Plex-Container-Start"))
            assertEquals("25", url.queryParameter("X-Plex-Container-Size"))
            assertEquals("203-0-113-20.abc.plex.direct", url.host)
            val type = if (paths.size == 1) "collection" else "movie"
            val body = """{"MediaContainer":{"Metadata":[{"ratingKey":"9","key":"https://invalid.example","type":"$type","title":"Test"}]}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = PlexClient(IptvHttpClient(http))
        val index = PlexCollectionRoute.index("7")
        val card = client.fetchSectionItems(base, "local", "test", index, 60, 25).single()
        assertEquals("collection", card.type)
        val members = requireNotNull(PlexCollectionRoute.members(index, card.ratingKey))
        assertEquals("movie", client.fetchSectionItems(base, "local", "test", members, 60, 25).single().type)
        assertEquals(listOf("/library/sections/7/collections", "/library/collections/9/children"), paths)
    }

    @Test
    fun cappedCollectionPagesKeepRawOffsetsUntilCard75AndEndOfIndex() = runBlocking {
        val offsets = mutableListOf<Int>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val start = checkNotNull(chain.request().url.queryParameter("X-Plex-Container-Start")).toInt()
            offsets.add(start)
            check(start in 0..119 && offsets.size <= 5)
            val cards = (start + 1..minOf(120, start + 25)).joinToString(",") { id ->
                // The first row lacks a rating key and must not change the next server offset.
                if (id == 1) "{}" else """{"ratingKey":"$id","type":"collection","title":"Shelf $id"}"""
            }
            val body = """{"MediaContainer":{"offset":$start,"totalSize":"120","Metadata":[$cards]}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = PlexClient(IptvHttpClient(http))
        val cards = mutableListOf<String>()
        var offset = 0
        do {
            val page = client.fetchSectionListing(
                "https://203-0-113-20.abc.plex.direct:32400", "local", "test",
                PlexCollectionRoute.index("7"), start = offset, size = 60,
            )
            offset = page.nextOffset
            cards.addAll(page.items.map { it.ratingKey })
        } while (page.hasMore)
        assertEquals(listOf(0, 25, 50, 75, 100), offsets)
        assertEquals(120, offset)
        assertEquals((2..120).map { it.toString() }, cards)
        assertEquals("75", cards[73])
    }

    @Test
    fun staleContainerOffsetCannotLoopAndEmptyPagesStopEvenWithAnOutdatedTotal() {
        val stale = """{"MediaContainer":{"offset":0,"totalSize":200,"Metadata":[{"ratingKey":"1","title":"First"}]}}"""
        assertFailsWith<okio.IOException> {
            PlexClient.parseSectionListing(stale, start = 60, size = 60)
        }
        val empty = """{"MediaContainer":{"offset":60,"totalSize":200,"Metadata":[]}}"""
        val page = PlexClient.parseSectionListing(empty, start = 60, size = 60)
        assertEquals(false, page.hasMore)
        assertEquals(60, page.nextOffset)
    }

    @Test
    fun unknownTotalsUseRawServerPageSizeAndCannotOverflow() {
        val raw = """{"MediaContainer":{"Metadata":[{},{"title":"Second","ratingKey":"2"}]}}"""
        val page = PlexClient.parseSectionListing(raw, start = 0, size = 2)
        assertEquals(1, page.items.size)
        assertEquals(2, page.nextOffset)
        assertEquals(true, page.hasMore)
        val last = PlexClient.parseSectionListing(raw, start = Int.MAX_VALUE - 1, size = 2)
        assertEquals(Int.MAX_VALUE, last.nextOffset)
        assertEquals(false, last.hasMore)
    }

    @Test
    fun rememberedServerMustBeUsableAndInTheCurrentAccount() {
        fun server(id: String) = PlexResourceServer(id, id, connections = listOf(PlexConnectionEndpoint("https://example.invalid")))
        val first = server("one")
        val preferred = server("two").copy(owned = false)
        val both = listOf(first, preferred)
        assertEquals(preferred, choosePlexServer(both, "two", true))
        assertEquals(first, choosePlexServer(both, "two", false))
        assertEquals(first, choosePlexServer(listOf(first), "two", true))
        assertNull(choosePlexServer(listOf(preferred.copy(connections = emptyList())), "two", true))
    }
}
