package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class XtreamProviderQuirksTest {

    @Test
    fun collapsesRepeatedIdenticalHttpSchemesWithoutTouchingMixedSchemes() {
        assertEquals(
            "https://tv.example.invalid",
            StreamUrlResolver.normalizeXtreamBaseUrl("https://https://tv.example.invalid/player_api.php"),
        )
        assertEquals(
            "http://tv.example.invalid",
            StreamUrlResolver.normalizeXtreamBaseUrl("http://http://http://tv.example.invalid/"),
        )
        assertEquals(
            "http://https://tv.example.invalid",
            StreamUrlResolver.normalizeXtreamBaseUrl("http://https://tv.example.invalid"),
        )
    }

    @Test
    fun treatsAuthOneWithExpiredStatusAsInactiveAndPrefersTs() {
        val expiredJson = """
            {"user_info":{"auth":1,"status":"Expired","max_connections":"1","exp_date":"1700000000","allowed_output_formats":["ts"]},"server_info":{"timezone":"Europe/London"}}
        """.trimIndent()
        val info = XtreamClient.parseAccountInfo(Buffer().writeUtf8(expiredJson))
        assertFalse(info.active)
        assertEquals("ts", XtreamClient.pickPreferredLiveExtension(info.allowedOutputFormats))
        assertEquals("ts", XtreamClient.pickPreferredLiveExtension(listOf("m3u8", "ts")))
    }

    @Test
    fun retriesLiveStreamsOnceWhenEdgeTransientlyReturnsRadioOnlyWithManyCategories() = runTest {
        val liveCalls = AtomicInteger(0)
        val catsJson = (1..25).joinToString(prefix = "[", postfix = "]") {
            """{"category_id":"$it","category_name":"Cat $it"}"""
        }
        val radioOnlyJson = """[{"stream_id":101,"name":"Radio One","category_id":"1","stream_type":"radio_streams"}]"""
        val fullLiveJson = """
            [
              {"stream_id":101,"name":"Radio One","category_id":"1","stream_type":"radio_streams"},
              {"stream_id":202,"name":"Live TV HD","category_id":"2","stream_type":"live"}
            ]
        """.trimIndent()
        val accountJson = """{"user_info":{"auth":1,"status":"Active","max_connections":"1","allowed_output_formats":["ts"]},"server_info":{"timezone":"UTC"}}"""
        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val query = req.url.query.orEmpty()
                val body = when {
                    "action=get_live_categories" in query -> catsJson
                    "action=get_live_streams" in query -> {
                        val attempt = liveCalls.incrementAndGet()
                        if (attempt == 1) radioOnlyJson else fullLiveJson
                    }
                    else -> accountJson
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = XtreamClient(IptvHttpClient(okClient))
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://tv.example.invalid",
            xtreamUsername = "sample",
            xtreamPassword = "fake",
        )
        val candidates = mutableListOf<MappedChannelCandidate>()
        client.fetchXtreamSourceStreamingAtDnsIndexAsync(
            sourceId = "src_test",
            secrets = secrets,
            userAgent = "Dialbird/3.5.8",
            includeSportsReplayVod = false,
        ) { candidates.add(it) }
        assertEquals(2, liveCalls.get())
        assertEquals(2, candidates.size)
        assertTrue(candidates.any { it.title == "Live TV HD" && it.streamRef == "xtream:live:202.ts" })
    }

    @Test
    fun normalizesUppercaseVodContainerExtension() {
        val vodJson = """[{"stream_id":7,"name":"Sample Movie (2026)","container_extension":"MP4","category_id":"1"}]"""
        val page = XtreamClient.parseVodStreams(
            source = Buffer().writeUtf8(vodJson),
            sourceId = "src_vod",
            categoryId = "1",
            categoryName = "Movies",
        )
        assertEquals(1, page.items.size)
        assertEquals("mp4", page.items[0].containerExt)
        assertEquals(VodKind.MOVIE, page.items[0].kind)
    }
}
