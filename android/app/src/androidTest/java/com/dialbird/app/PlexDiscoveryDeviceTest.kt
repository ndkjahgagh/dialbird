package com.dialbird.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.buildPlexHomeRows
import com.dialbird.app.plex.fetchWatchHistory
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlexDiscoveryDeviceTest {
    @Test
    fun recentEpisodeRanksItsSuccessorWithoutReplacingTheHistoryCard() = runBlocking {
        val base = "https://203-0-113-20.abc.plex.direct:32400"
        val responses = mapOf(
            "/hubs" to """{"MediaContainer":{"Hub":[
                {"hubIdentifier":"home.continue","title":"Continue Watching","Metadata":[
                  {"ratingKey":"film","title":"Film","type":"movie","lastViewedAt":10,"viewOffset":10000}]},
                {"hubIdentifier":"home.ondeck","title":"On Deck","Metadata":[
                  {"ratingKey":"next","type":"episode","title":"Next","grandparentRatingKey":"series"}]}
            ]}}""",
            "/library/sections/2/all" to """{"MediaContainer":{"Metadata":[
                {"ratingKey":"seen","type":"episode","title":"Seen","grandparentRatingKey":"series",
                 "viewCount":1,"lastViewedAt":30}
            ]}}""",
        )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = responses[request.url.encodedPath] ?: throw IOException("Unexpected request")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = PlexClient(IptvHttpClient(http))
        val hubs = client.fetchHomeHubs(base, "profile", "test")
        val history = client.fetchWatchHistory(base, "profile", "test", listOf(PlexLibrarySection("2", "Series", "show")))
        val rows = buildPlexHomeRows(hubs, history)
        assertEquals(listOf(PLEX_CONTINUE_WATCHING_HUB_ID, PLEX_WATCH_HISTORY_HUB_ID), rows.map { it.hubIdentifier })
        assertEquals(listOf("next", "film"), rows.first().items.map { it.ratingKey })
        assertEquals("seen", rows.last().items.single().ratingKey)
    }

    @Test
    fun invalidDirectoryCannotConfirmAControllerOrHideANormalServer() = runBlocking {
        val resources = """[
            {"name":"Main","product":"Plex Media Server","owned":true,"provides":"server",
             "clientIdentifier":"main","accessToken":"main-token",
             "connections":[{"uri":"https://main.example.org:32400","local":false}]},
            {"name":"Secondary","product":"Plex Media Server","owned":true,"provides":"controller",
             "clientIdentifier":"other","accessToken":"scoped",
             "connections":[{"uri":"https://other.example.org:32400","local":false}]}
        ]"""
        val partial = """<MediaContainer><Server owned="1" machineIdentifier="other"/>"""
        for (directory in listOf(partial, "<!DOCTYPE MediaContainer>$partial</MediaContainer>")) {
            val paths = CopyOnWriteArrayList<String>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                paths.add(path)
                val body = when (path) {
                    "/api/v2/resources" -> resources.toResponseBody("application/json".toMediaType())
                    "/pms/servers.xml" -> directory.toResponseBody("application/xml".toMediaType())
                    else -> throw IOException("Unexpected discovery request")
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
            }.build()
            val servers = PlexClient(IptvHttpClient(http)).fetchResources("account", "device")
            assertEquals(listOf("main"), servers.map { it.clientIdentifier })
            assertEquals(listOf("/api/v2/resources", "/pms/servers.xml"), paths.toList())
        }
    }

    @Test
    fun ownedControllerIsConfirmedByAndroidXmlParserAndTokenlessIdentity() = runBlocking {
        val base = "https://203-0-113-20.abc.plex.direct:32400"
        val requests = CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val path = request.url.encodedPath
            val body = when (path) {
                "/api/v2/resources" -> """[{"name":"Home","product":"Plex Media Server","owned":true,
                    "provides":"controller","clientIdentifier":"home","accessToken":"scoped",
                    "connections":[{"uri":"$base","address":"203.0.113.20","local":false}]}]"""
                "/pms/servers.xml" -> """<MediaContainer size="1">
                    <Server owned="1" machineIdentifier="home" accessToken="ignored"/>
                    </MediaContainer>"""
                "/identity" -> """{"MediaContainer":{"machineIdentifier":"home"}}"""
                else -> throw IOException("Unexpected discovery request")
            }
            val type = if (path.endsWith(".xml")) "application/xml" else "application/json"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody(type.toMediaType())).build()
        }.build()

        val server = PlexClient(IptvHttpClient(http)).fetchResources("account", "device").single()
        assertEquals("home", server.clientIdentifier)
        assertEquals("scoped", server.accessToken)
        assertEquals(listOf(base), server.wanBaseUrls)
        assertEquals(listOf("/api/v2/resources", "/pms/servers.xml", "/identity"), requests.map { it.url.encodedPath })
        assertEquals("https://plex.tv/pms/servers.xml", requests[1].url.toString())
        assertEquals("account", requests[1].header("X-Plex-Token"))
        assertEquals("device", requests[1].header("X-Plex-Client-Identifier"))
        assertEquals("$base/identity", requests.last().url.toString())
        assertNull(requests.last().header("X-Plex-Token"))
    }
}
