package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.playback.ProxyTrustStore
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexTranscodeDecision
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlexRelayTest {
    private val direct = "https://203-0-113-20.abc.plex.direct:32400"
    private val relay = "https://198-51-100-9.abc.plex.direct:8443"

    private fun client(requests: MutableList<Request>, vararg connections: Pair<String, Boolean>) = PlexClient(
        IptvHttpClient(
            OkHttpClient.Builder().addInterceptor { chain ->
                requests += chain.request()
                val body = connections.joinToString(",", """[{"name":"Den","clientIdentifier":"SRV-1","provides":"server","connections":[""", "]}]") {
                    """{"uri":"${it.first}","local":false,"relay":${it.second}}"""
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build(),
        ),
    )

    @Test
    fun onlyASecurePublicPlexRelayAddressIsAccepted() = runBlocking {
        val requests = mutableListOf<Request>()
        val plex = client(
            requests,
            direct to false,
            relay to true,
            "http://198-51-100-9.abc.plex.direct:8443" to true,
            "https://relay.example.com:8443" to true,
            "https://198-51-100-9.abc.plex.direct.example.com:8443" to true,
            "https://192-168-0-9.abc.plex.direct:8443" to true,
        )
        val server = assertNotNull(plex.fetchServerRoutes("account-token", "client-1", "srv-1"))
        assertEquals(listOf(relay), server.relayBaseUrls)
        assertEquals(listOf(direct), server.wanBaseUrls)
        assertTrue(server.lanBaseUrls.isEmpty() && server.tailscaleBaseUrls.isEmpty())
        assertEquals("1", requests.single().url.queryParameter("includeRelay"))
        assertNull(plex.fetchServerRoutes("account-token", "client-1", "srv-2"))

        requests.clear()
        val signIn = plex.fetchResources("account-token", "client-1").single()
        assertEquals("0", requests.single().url.queryParameter("includeRelay"))
        assertEquals(listOf(direct), signIn.connections.map { it.uri }, "Sign-in stores what it finds, so it must not see relay")
    }

    @Test
    fun relayPlansStayWithinItsLimit() = runBlocking {
        val decisions = mutableListOf<Pair<String, Boolean>>()
        val planner = PlexPlaybackPlanner(transcodeDecisionFetcher = { url, _, allowPrivateLan ->
            decisions += url to allowPrivateLan
            PlexTranscodeDecision(generalDecisionCode = 1000, videoDecision = "copy", audioDecision = "copy")
        })
        val route = PlexEndpointProbeResult(baseUrl = relay, tier = PlexRouteTier.RELAY, machineIdentifier = "srv-1")
        suspend fun plan(bitrateKbps: Int, mode: PlexPlaybackMode, remoteMaxKbps: Int = 20_000) = planner.planPlayback(
            config = PlexConfig(
                enabled = true, accountToken = "account-token", serverAccessToken = "server-token", remoteMaxBitrateKbps = remoteMaxKbps,
            ),
            item = PlexMediaItem(
                ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Film",
                media = listOf(
                    PlexMediaVersion(bitrateKbps = bitrateKbps, parts = listOf(PlexMediaPart(id = 7L, key = "/library/parts/7/file.mkv"))),
                ),
            ),
            route = route,
            modeOverride = mode,
        )

        for (mode in PlexPlaybackMode.entries) for (bitrate in listOf(20_000, 0)) {
            val plan = plan(bitrate, mode)
            assertTrue(plan.isTranscode, "$mode at $bitrate kbps")
            assertTrue("maxVideoBitrate=1200&videoResolution=1280x720" in plan.primaryUrl, plan.primaryUrl)
            assertTrue("location=wan" in plan.primaryUrl)
            assertEquals(1_200, plan.bitrateKbps)
            assertFalse(plan.allowPrivateLan)
        }
        assertTrue("maxVideoBitrate=800&" in plan(20_000, PlexPlaybackMode.AUTO, remoteMaxKbps = 800).primaryUrl)
        assertTrue("maxVideoBitrate=1200&" in plan(20_000, PlexPlaybackMode.AUTO, remoteMaxKbps = 0).primaryUrl)
        assertTrue(plan(900, PlexPlaybackMode.AUTO).isDirectPlay, "A file that fits needs no conversion")
        assertTrue(decisions.none { it.second }, "Relay never gets private-network access")
    }

    @Test
    fun higherDecisionBitrateTriggersConversionAndPreservesTheReportedRate() = runBlocking {
        val planner = PlexPlaybackPlanner(transcodeDecisionFetcher = { _, _, _ ->
            PlexTranscodeDecision(generalDecisionCode = 1000, videoDecision = "copy", bitrateKbps = 8_000)
        })
        val plan = planner.planPlayback(
            config = PlexConfig(enabled = true, accountToken = "fixture", serverAccessToken = "token", remoteMaxBitrateKbps = 2_000),
            item = PlexMediaItem(
                ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Film",
                media = listOf(PlexMediaVersion(parts = listOf(PlexMediaPart(id = 7L, key = "/library/parts/7/file.mkv")))),
            ),
            route = PlexEndpointProbeResult(baseUrl = direct, tier = PlexRouteTier.WAN, machineIdentifier = "srv-1"),
            modeOverride = PlexPlaybackMode.AUTO,
        )
        assertTrue(plan.isTranscode)
        assertEquals(2_000, plan.requestedBitrateKbps)
        assertEquals(8_000, plan.bitrateKbps)
        assertTrue("maxVideoBitrate=2000" in plan.primaryUrl)
    }

    @Test
    fun aPublicPlexAddressKeepsItsNameForThePlayer() {
        for (public in listOf("$relay/video/start.m3u8?a=1", "$direct/library/parts/7/file.mkv")) {
            assertEquals(public to null, LanHostAddressPolicy.rewritePlexDirectForMpv(public))
        }
        assertEquals(
            "https://192.168.0.50:32400/a" to "192-168-0-50.abc.plex.direct",
            LanHostAddressPolicy.rewritePlexDirectForMpv("https://192-168-0-50.abc.plex.direct:32400/a"),
        )
        // The proxy that opens the kept name must not ask DNS where it points.
        assertEquals(
            listOf("198.51.100.9"),
            ProxyTrustStore.guardedDns.lookup("198-51-100-9.abc.plex.direct").map { it.hostAddress },
        )
    }
}
