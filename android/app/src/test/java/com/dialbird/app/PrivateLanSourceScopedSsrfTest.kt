package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

class PrivateLanSourceScopedSsrfTest {

    private fun capturingClient(captured: AtomicReference<Request?>) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            captured.set(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("ok".toResponseBody()).build()
        }
        .build()

    @Test
    fun providerFetchesAreTaggedPublicOnlyUnlessCallerOptsIntoLan() {
        val captured = AtomicReference<Request?>(null)
        val http = IptvHttpClient(capturingClient(captured))

        http.openStream("https://provider.example/playlist.m3u").close()
        val defaultTag = captured.get()!!.tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertEquals(false, defaultTag?.allowPrivateLan)

        http.openStream("http://192.168.1.10:9191/output/m3u", allowPrivateLan = true).close()
        val lanTag = captured.get()!!.tag(IptvHttpClient.OriginZonePolicy::class.java)
        assertEquals(true, lanTag?.allowPrivateLan)

        assertEquals("ok", runBlocking { http.fetchTextAsync("https://site.api.espn.example/scoreboard") })
        assertEquals(false, captured.get()!!.tag(IptvHttpClient.OriginZonePolicy::class.java)?.allowPrivateLan)
    }

    @Test
    fun sharedClientBlocksUntaggedPrivateLanRequests() {
        val untagged = Request.Builder().url("http://192.168.1.1/cgi-bin/logo.png").build()
        try {
            val client = IptvHttpClient.sharedBaseClient.newBuilder()
                .addInterceptor { throw AssertionError("Request reached transport without a LAN gate") }
                .build()
            client.newCall(untagged).execute().close()
            fail("Untagged request to a private LAN IP must be blocked by default")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("private LAN", ignoreCase = true))
        }
    }

    private fun pin(host: String, port: Int) = LanArtworkOriginPolicy.Pin(host, LanArtworkOriginPolicy.portKey(port))

    @Test
    fun lanArtworkOriginsComeOnlyFromConfiguredPrivateLanSources() {
        val origins = LanArtworkOriginPolicy.lanSourceOrigins(
            listOf(
                SourceSecrets(playlistUrl = "http://192.168.1.10:9191/output/m3u?username=x"),
                SourceSecrets(xtreamBaseUrl = "http://Dispatcharr.local:9191"),
                SourceSecrets(hdhomerunHost = "10.0.0.40"),
                SourceSecrets(playlistUrl = "https://public-provider.example/list.m3u"),
                SourceSecrets(playlistUrl = "content://com.android.providers.downloads/document/1"),
            ),
        )
        assertEquals(
            setOf(pin("192.168.1.10", 9191), pin("dispatcharr.local", 9191), pin("10.0.0.40", 80)),
            origins,
        )
    }

    @Test
    fun artworkPinningAllowsOnlyTheConfiguredLanOrigin() {
        val configured = setOf(pin("192.168.1.10", 9191), pin("dispatcharr.local", 9191), pin("nas.lan", 443))
        assertEquals(pin("192.168.1.10", 9191), LanArtworkOriginPolicy.pinnedLanOriginFor("192.168.1.10", 9191, configured))
        assertEquals(pin("dispatcharr.local", 9191), LanArtworkOriginPolicy.pinnedLanOriginFor("Dispatcharr.LOCAL.", 9191, configured))
        // Another service on the same LAN machine (e.g. a NAS admin UI) is never reachable via logos.
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("192.168.1.10", 5000, configured))
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("192.168.1.10", 80, configured))
        // An HTTPS reverse proxy that emits http:// logo URLs still matches (80 and 443 share a key).
        assertEquals(pin("nas.lan", 443), LanArtworkOriginPolicy.pinnedLanOriginFor("nas.lan", 80, configured))
        // Another LAN device (e.g. the router) referenced by a playlist logo is never allowed.
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("192.168.1.1", 9191, configured))
        // Public artwork stays on the public-only path.
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("cdn.example.com", 443, configured))
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("192.168.1.10", 9191, emptySet()))
        // A public host that somehow got registered is still not treated as LAN-pinned.
        assertNull(LanArtworkOriginPolicy.pinnedLanOriginFor("cdn.example.com", 443, setOf(pin("cdn.example.com", 443))))
    }

    @Test
    fun pinnedArtworkRedirectsMayNotPivotToOtherLanOrigins() {
        val pin = pin("192.168.1.10", 9191)
        assertTrue(LanArtworkOriginPolicy.isHopAllowed(pin, "192.168.1.10", 9191, peerIsPrivateLan = true))
        assertTrue(LanArtworkOriginPolicy.isHopAllowed(pin, "cdn.example.com", 443, peerIsPrivateLan = false))
        assertFalse(LanArtworkOriginPolicy.isHopAllowed(pin, "192.168.1.10", 22, peerIsPrivateLan = true))
        assertFalse(LanArtworkOriginPolicy.isHopAllowed(pin, "192.168.1.1", 9191, peerIsPrivateLan = true))
        assertFalse(LanArtworkOriginPolicy.isHopAllowed(pin, "rebind.example.com", 9191, peerIsPrivateLan = true))
    }

    @Test
    fun registryFollowsConfiguredSecrets() {
        try {
            LanArtworkOriginPolicy.updateFromSecrets(listOf(SourceSecrets(playlistUrl = "http://192.168.50.2:9191/m3u")))
            assertEquals(setOf(pin("192.168.50.2", 9191)), LanArtworkOriginPolicy.configuredLanOrigins())
            LanArtworkOriginPolicy.updateFromSecrets(emptyList())
            assertTrue(LanArtworkOriginPolicy.configuredLanOrigins().isEmpty())
        } finally {
            LanArtworkOriginPolicy.clear()
        }
    }
}
