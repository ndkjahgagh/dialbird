package com.dialbird.app

import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.HdHomeRunLineupEntry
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
import java.util.concurrent.CopyOnWriteArrayList

/** Dispatcharr-style HDHomeRun base paths (sanitized fixtures only). */
class HdHomeRunBasePathTest {

    @Test
    fun normalizeBaseKeepsPortAndPath() {
        assertEquals("192.168.1.50:9191/hdhr", HdHomeRunClient.normalizeBase("http://192.168.1.50:9191/hdhr/"))
        assertEquals("192.168.1.50:9191/hdhr", HdHomeRunClient.normalizeBase("192.168.1.50:9191/hdhr/discover.json"))
        assertEquals("192.168.1.50:9191/hdhr/Kids", HdHomeRunClient.normalizeBase("192.168.1.50:9191/hdhr/Kids/lineup.json?x=1"))
        assertEquals("192.168.1.40", HdHomeRunClient.normalizeBase("192.168.1.40"))
        assertEquals("192.168.1.40", HdHomeRunClient.normalizeBase("http://192.168.1.40/discover.json"))
        assertEquals("", HdHomeRunClient.normalizeBase("192.168.1.50:9191/../admin"))
        assertEquals("", HdHomeRunClient.normalizeBase("192.168.1.50:9191/hd hr"))
        assertEquals("", HdHomeRunClient.normalizeBase("192.168.1.50:9191/a\"b"))
        assertEquals("", HdHomeRunClient.normalizeBase(""))
    }

    @Test
    fun isValidLanBaseRejectsPublicHosts() {
        assertTrue(HdHomeRunClient.isValidLanBase("192.168.1.50:9191/hdhr"))
        assertTrue(HdHomeRunClient.isValidLanBase("192.168.1.40"))
        assertFalse(HdHomeRunClient.isValidLanBase("8.8.8.8/hdhr"))
        assertFalse(HdHomeRunClient.isValidLanBase("tv.example.com:9191/hdhr"))
        assertFalse(HdHomeRunClient.isValidLanBase("192.168.1.50:9191/../x"))
        // Authority-only helpers are unchanged.
        assertEquals("192.168.1.50:9191", HdHomeRunClient.normalizeHost("192.168.1.50:9191/hdhr"))
    }

    private fun fakeClient(seen: MutableList<String>, routes: (String) -> Pair<Int, String>) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            seen.add(req.url.toString())
            val (code, body) = routes(req.url.toString())
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
        .build()

    private val discover = """{"FriendlyName":"Dispatcharr HDHomeRun","ModelNumber":"HDTC-2US","DeviceID":"12345678",""" +
        """"TunerCount":101,"BaseURL":"http://192.168.1.50:9191/hdhr","LineupURL":"http://192.168.1.99:9191/hdhr/lineup.json"}"""
    private val lineup = """[{"GuideNumber":"102","GuideName":"Example NBC 2","URL":"http://192.168.1.50:9191/proxy/ts/stream/5f0c2a7e-91b3-4d6a-8e21-3c7b9d0f4a12?output_format=mpegts","Guide_ID":"102","Station":"102"},""" +
        """{"GuideNumber":"205.1","GuideName":"Example Sports","URL":"http://192.168.1.50:9191/proxy/ts/stream/0b6e4d2c-7a19-4f38-b5c1-9e2d8a7f6b30?output_format=mpegts"}]"""

    @Test
    fun fetchesUseTheBasePathAndPinTheLineupToTheBaseOrigin() {
        val seen = CopyOnWriteArrayList<String>()
        val client = HdHomeRunClient(
            fakeClient(seen) { url ->
                when {
                    url.endsWith("/discover.json") -> 200 to discover
                    url.endsWith("/lineup.json") -> 200 to lineup
                    else -> 404 to ""
                }
            },
        )
        val info = runBlocking { client.fetchDiscoverInfoAsync("http://192.168.1.50:9191/hdhr/") }
        assertEquals("http://192.168.1.50:9191/hdhr/discover.json", seen.last())
        assertTrue(DispatcharrUrls.looksLikeDispatcharr(info.friendlyName))

        val result = runBlocking { client.fetchLineupAsync("192.168.1.50:9191/hdhr") }
        // LineupURL on a different LAN host is ignored in favour of {base}/lineup.json.
        assertEquals("http://192.168.1.50:9191/hdhr/lineup.json", seen.last())
        assertEquals(2, result.candidates.size)
        assertEquals(5, result.info.tunerCount)
        assertEquals(listOf(102, 205), result.candidates.map { it.channelNumber })
    }

    @Test
    fun lineupUrlOnSameOriginIsAccepted() {
        val client = HdHomeRunClient()
        assertEquals(
            "http://192.168.1.50:9191/hdhr/lineup.json",
            client.resolveSafeLineupUrl("192.168.1.50:9191/hdhr", "http://192.168.1.50:9191/hdhr/lineup.json"),
        )
        assertEquals(
            "http://192.168.1.50:9191/hdhr/lineup.json",
            client.resolveSafeLineupUrl("192.168.1.50:9191/hdhr", "http://192.168.1.50:8080/lineup.json"),
        )
        assertEquals(
            "http://192.168.1.40:80/lineup.json",
            client.resolveSafeLineupUrl("192.168.1.40", "http://192.168.1.40:80/lineup.json"),
        )
    }

    @Test
    fun mapsDispatcharrStyleLineup() {
        val client = HdHomeRunClient()
        val info = HdHomeRunDiscoverInfo(friendlyName = "Dispatcharr HDHomeRun", deviceId = "12345678", tunerCount = 101)
        val result = client.mapLineupEntries(
            "192.168.1.50:9191/hdhr",
            info,
            listOf(
                HdHomeRunLineupEntry(guideNumber = "102", guideName = "Example NBC 2", url = "http://192.168.1.50:9191/proxy/ts/stream/5f0c2a7e-91b3-4d6a-8e21-3c7b9d0f4a12"),
                HdHomeRunLineupEntry(guideNumber = "300", guideName = "Example Public", url = "http://203.0.113.5/stream"),
            ),
        )
        assertEquals(1, result.candidates.size)
        assertEquals("102 Example NBC 2", result.candidates[0].title)
        assertEquals("hdhr:12345678:102", result.candidates[0].identityKey)
    }
}
