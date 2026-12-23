package com.dialbird.app

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinChapter
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinSeekMetadata
import com.dialbird.app.jellyfin.JellyfinTrickplayManifest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

class JellyfinSeekMetadataParsingTest {
    private fun sheet(width: Int, interval: Long = 10_000L, tile: Int = 10, count: Int = 100) =
        """{"Width":$width,"Height":180,"TileWidth":$tile,"TileHeight":10,"ThumbnailCount":$count,"Interval":$interval,"Bandwidth":1}"""

    private fun trickplay(body: String) = JellyfinClient.parseSeekMetadata("""{"Id":"m1","Trickplay":$body}""", "m1", "ab-12").trickplay

    @Test
    fun requestsTheItemFromTheSignedInServerAndParsesBothFeatures() = runTest {
        val requests = CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = """{"Id":"m1","RunTimeTicks":36000000000,
                "Chapters":[{"StartPositionTicks":0,"Name":"Opening","ImageTag":"t"},{"StartPositionTicks":600000000,"Name":"Chase"}],
                "Trickplay":{"ab12":{"320":${sheet(320)}}}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val config = JellyfinConfig(enabled = true, serverUrl = "https://jf.example.com", userId = "u1", accessToken = "tok1")

        val metadata = JellyfinClient(IptvHttpClient(http)).fetchSeekMetadataAsync(config, "m1", "ab12")

        assertEquals("https://jf.example.com/Users/u1/Items/m1", requests.single().url.toString())
        assertEquals(listOf(JellyfinChapter("Opening", 0L, "t"), JellyfinChapter("Chase", 60_000L)), metadata.chapters)
        assertEquals(JellyfinTrickplayManifest("ab12", 320, 180, 10, 10, 100, 10_000L), metadata.trickplay)
    }

    @Test
    fun chaptersAreSortedAndUnusableOnesDropped() {
        val chapters = JellyfinClient.parseSeekMetadata(
            """{"Id":"m1","RunTimeTicks":1000000000,"Chapters":[
                {"StartPositionTicks":500000000,"Name":"Second"},
                {"StartPositionTicks":0},
                {"StartPositionTicks":500000000,"Name":"Duplicate"},
                {"StartPositionTicks":-1,"Name":"Negative"},
                {"StartPositionTicks":1000000000,"Name":"Past the end"},
                {"Name":"No start"}, null, 7]}""",
            "m1",
            "ab12",
        ).chapters
        assertEquals(listOf(JellyfinChapter("", 0L), JellyfinChapter("Second", 50_000L)), chapters)
    }

    @Test
    fun thumbnailsMatchOnlyThePlayingMediaSource() {
        assertNotNull(trickplay("""{"AB12":{"320":${sheet(320)}}}"""), "ids compare without case or dashes")
        assertNull(trickplay("""{"other":{"320":${sheet(320)}}}"""))
    }

    @Test
    fun thumbnailResolutionPrefersTheSmallestAdequateWidth() {
        assertEquals(320, trickplay("""{"ab12":{"640":${sheet(640)},"320":${sheet(320)},"160":${sheet(160)}}}""")?.width)
        assertEquals(240, trickplay("""{"ab12":{"160":${sheet(160)},"240":${sheet(240)}}}""")?.width)
    }

    @Test
    fun malformedOrOversizedThumbnailSheetsAreIgnored() {
        for (bad in listOf(sheet(320, interval = 0L), sheet(320, tile = 0), sheet(320, tile = 1_000), sheet(-1), sheet(320, count = 0), "[]")) {
            assertNull(trickplay("""{"ab12":{"320":$bad}}"""), bad)
        }
    }

    @Test
    fun otherItemsAndInvalidJsonGiveNothing() {
        val other = """{"Id":"m2","Chapters":[{"StartPositionTicks":0,"Name":"Wrong film"}]}"""
        for (raw in listOf(other, "", "[]", "not json", """{"Id":"m1","Chapters":{},"Trickplay":[]}""")) {
            assertEquals(JellyfinSeekMetadata(), JellyfinClient.parseSeekMetadata(raw, "m1", "ab12"), raw)
        }
    }

    @Test
    fun discoveredServerNamesCannotDisguiseTheirAddress() {
        val server = JellyfinClient.parseDiscoveryResponse(
            """{"Address":"http://192.168.1.50:8096","Id":"x","Name":"Den\u202E\n\u2066Server${"x".repeat(200)}"}""",
        )
        assertNotNull(server)
        assertTrue(server.name.startsWith("DenServer"))
        assertEquals(80, server.name.length)
        assertEquals("http://192.168.1.50:8096", server.address)
    }
}
