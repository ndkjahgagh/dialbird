package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.plex.*
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.*

class PlexPlaybackContinuityTest {
    private val first = PlexMediaPart(1, "/parts/1", durationMs = 2_700_000)
    private val second = first.copy(id = 2, key = "/parts/2")
    private val film = PlexMediaItem("42", "/metadata/42", type = "movie", title = "Film",
        durationMs = 5_400_000, media = listOf(PlexMediaVersion(90, parts = listOf(first, second))))

    @Test fun resumeAndSeekRespectPartBoundariesAndVersions() {
        val span = assertNotNull(PlexPartSpan.resolve(film, first, 3_120_000))
        assertEquals(2L, span.partId)
        assertEquals(420_000L, span.localTime(3_120_000))
        assertEquals(3_120_000L, span.titleTime(420_000))
        assertEquals(1L, PlexPartSpan.resolve(film, second, 2_699_999)?.partId)
        assertEquals(2L, PlexPartSpan.resolve(film, first, 2_700_000)?.partId)
        assertNull(PlexPartSpan.resolve(film.copy(durationMs = 2_700_000), first, 0))
        for (other in listOf(second.copy(durationMs = 0), second.copy(exists = false), second.copy(accessible = false))) {
            assertNull(PlexPartSpan.resolve(film.copy(media = listOf(PlexMediaVersion(parts = listOf(first, other)))), first, 0))
        }
        assertNull(PlexPartSpan.resolve(film.copy(media = listOf(PlexMediaVersion(parts = listOf(first)),
            PlexMediaVersion(parts = listOf(second)))), first, 0))
    }

    @Test fun subtitleSearchRequiresAnUnambiguousNewStream() {
        val raw = """{"MediaContainer":{"Stream":[
            {"key":"fixture","codec":"srt","providerTitle":"Test","languageCode":"eng","hearingImpaired":true},
            {"key":"fixture","codec":"srt","providerTitle":"Test","languageCode":"eng","hearingImpaired":true},
            {"key":"already","codec":"srt","providerTitle":"Test","downloaded":true}
        ]}}"""
        val option = PlexClient.parseSubtitleMatches(raw, "42", "eng").single()
        val stream = PlexMediaStream(3, 3, "srt", languageCode = "eng", key = "/streams/3", hearingImpaired = true)
        val update = first.copy(streams = listOf(stream))
        assertEquals(3L, option.addedStream(first, update)?.id)
        assertNull(option.addedStream(update, update))
        assertNull(option.addedStream(first, update.copy(streams = listOf(stream, stream.copy(id = 4)))))
        assertNull(option.addedStream(first, update.copy(streams = listOf(stream.copy(hearingImpaired = false)))))
        assertFails { PlexClient.parseSubtitleMatches("{}", "42", "eng") }
    }

    @Test fun lookupIsReadOnlyAndDeniedSubtitleAddIsNotResubmitted() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val lookup = request.method == "GET"
            val payload = if (lookup) """{"MediaContainer":{"Stream":[{"key":"provider://choice?lang=en&id=1",
                "languageCode":"eng","providerTitle":"Fixture","codec":"srt","forced":true}]}}""" else "{}"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (lookup) 200 else 403).message("fixture")
                .body(payload.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = PlexClient(IptvHttpClient(http))
        val base = "https://203-0-113-20.abc.plex.direct:32400"
        val selected = client.findSubtitles(base, "fixture-token", "client", "42", "eng", true, false).single()
        assertEquals(listOf("GET"), requests.map { it.method })
        assertFailsWith<java.io.IOException> { client.addSubtitle(base, "fixture-token", "client", selected) }
        assertEquals(listOf("GET", "PUT"), requests.map { it.method })
        for (request in requests) {
            assertEquals("/library/metadata/42/subtitles", request.url.encodedPath)
            assertEquals("eng", request.url.queryParameter("language"))
            assertEquals("1", request.url.queryParameter("forced"))
            assertEquals("fixture-token", request.header("X-Plex-Token"))
            assertNull(request.url.queryParameter("X-Plex-Token"))
            val lookup = request.method == "GET"
            if (!lookup) assertEquals("provider://choice?lang=en&id=1", request.url.queryParameter("key"))
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun tierStartTimesAndIdentityAreBounded() = runTest {
        val cfg = PlexConfig(serverMachineId = "a", lanBaseUrls = listOf("lan"),
            tailscaleBaseUrls = listOf("overlay"), wanBaseUrls = listOf("wan"))
        repeat(30) {
            for (local in listOf(true, false)) {
                val calls = mutableListOf<String>()
                val racer = PlexEndpointRacer(identityProbe = { url, _, _ ->
                    calls += url
                    delay(if (local || url == "wan") 50L else 5_000L)
                    PlexEndpointProbeResult(url, PlexRouteTier.WAN, "a")
                })
                val start = testScheduler.currentTime
                assertEquals(if (local) "lan" else "wan", racer.raceBestEndpoint(cfg)?.baseUrl)
                assertEquals(
                    if (local) 50L else PlexEndpointRacer.LAN_HTTP_TIMEOUT_MS,
                    testScheduler.currentTime - start,
                )
                assertEquals(if (local) listOf("lan") else listOf("lan", "overlay", "wan"), calls)
            }
        }
        // When LAN fails fast (null before WAN completes), WAN still resolves at its 450ms completion time.
        val fastFailLanRacer = PlexEndpointRacer(identityProbe = { url, _, _ ->
            delay(50L)
            if (url == "wan") PlexEndpointProbeResult(url, PlexRouteTier.WAN, "a") else null
        })
        val fastFailStart = testScheduler.currentTime
        assertEquals("wan", fastFailLanRacer.raceBestEndpoint(cfg)?.baseUrl)
        assertEquals(450L, testScheduler.currentTime - fastFailStart)
        val mismatched = PlexEndpointRacer(identityProbe = { url, _, _ ->
            PlexEndpointProbeResult(url, PlexRouteTier.WAN, if (url == "lan") "" else "other")
        })
        assertNull(mismatched.raceBestEndpoint(cfg))
    }
}
