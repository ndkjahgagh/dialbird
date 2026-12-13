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
