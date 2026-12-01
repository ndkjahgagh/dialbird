package com.dialbird.app

import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TV-home poster admission for LAN Dispatcharr logo caches, and Cast handling of Dispatcharr URLs.
 * Sanitized fakes only (192.168.1.50:9191, logo ids 9001+, made-up UUIDs and XC credentials).
 */
class DispatcharrTvHomePosterTest {

    private val dispatcharrSecrets = SourceSecrets(
        dispatcharrUrl = "http://192.168.1.50:9191",
        xtreamUsername = "exampleuser",
        xtreamPassword = "examplepass",
    )
    private val pins: Set<LanArtworkOriginPolicy.Pin> =
        LanArtworkOriginPolicy.lanSourceOrigins(listOf(dispatcharrSecrets))

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun configuredDispatcharrOriginIsPinned() {
        assertEquals(setOf(LanArtworkOriginPolicy.pinOf("192.168.1.50", 9191)), pins)
    }

    @Test
    fun admitsLogoOnConfiguredDispatcharrOrigin() {
        val url = "http://192.168.1.50:9191/api/channels/logos/9001/cache/"
        val admitted = TvHomeChannelPublisher.posterUrlAdmission(url, pins)
        assertNotNull(admitted)
        assertEquals(url, admitted!!.first)
        assertEquals(LanArtworkOriginPolicy.pinOf("192.168.1.50", 9191), admitted.second)

        // Surrounding whitespace is trimmed, the pin still applies.
        val padded = TvHomeChannelPublisher.posterUrlAdmission("  $url  ", pins)
        assertEquals(url, padded?.first)
    }

    @Test
    fun rejectsOtherPortsHostsTokensAndEmptyRegistry() {
        // Same host, different port (e.g. the NAS admin UI).
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://192.168.1.50:8080/api/channels/logos/9001/cache/", pins))
        // Different LAN host on the same port.
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://192.168.1.60:9191/api/channels/logos/9001/cache/", pins))
        // Credential-bearing query on the pinned origin.
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://192.168.1.50:9191/api/channels/logos/9001/cache/?token=abc123", pins))
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://192.168.1.50:9191/api/channels/logos/9002/cache/?apikey=zzz", pins))
        // Userinfo on the pinned origin.
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://u:p@192.168.1.50:9191/api/channels/logos/9001/cache/", pins))
        // Cold process (registry not hydrated yet): LAN logos fall back to the default poster.
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("http://192.168.1.50:9191/api/channels/logos/9001/cache/", emptySet()))
        // Blank input.
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("   ", pins))
        assertNull(TvHomeChannelPublisher.posterUrlAdmission(null, pins))
    }

    @Test
    fun publicLogosStillAdmittedAndStillScreenedForSensitiveKeys() {
        val pub = TvHomeChannelPublisher.posterUrlAdmission("https://cdn.example.com/nbc2.png", pins)
        assertNotNull(pub)
        assertEquals("https://cdn.example.com/nbc2.png", pub!!.first)
        assertNull(pub.second)

        val pubNoPins = TvHomeChannelPublisher.posterUrlAdmission("https://cdn.example.com/sports1.png", emptySet())
        assertEquals("https://cdn.example.com/sports1.png", pubNoPins?.first)

        assertNull(TvHomeChannelPublisher.posterUrlAdmission("https://cdn.example.com/logo.png?token=abc", pins))
        assertNull(TvHomeChannelPublisher.posterUrlAdmission("https://cdn.example.com/logo.png?user=a", pins))
    }

    @Test
    fun castRewriteIsNoOpForDispatcharrXcLiveUrls() {
        val xc = "http://192.168.1.50:9191/live/exampleuser/examplepass/42"
        assertEquals(xc, CastStreamPlanner.rewriteXtreamLiveTsToHls(xc, SourceType.DISPATCHARR, isLive = true))
        // Even an XC-style `.ts` form from Dispatcharr is never turned into a non-existent `.m3u8`.
        val xcTs = "http://192.168.1.50:9191/live/exampleuser/examplepass/42.ts"
        assertEquals(xcTs, CastStreamPlanner.rewriteXtreamLiveTsToHls(xcTs, SourceType.DISPATCHARR, isLive = true))
        assertEquals(xcTs, CastStreamPlanner.rewriteXtreamLiveTsToHls(xcTs, SourceType.DISPATCHARR, isLive = true, streamRefHint = "xtream:live:42.ts"))
    }

    @Test
    fun castPlanForDispatcharrIsNotTreatedAsHdHomeRunAndKeepsLanLogoOff() {
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(dispatcharrSecrets))
        val proxy = "http://192.168.1.50:9191/proxy/ts/stream/3f6c2a1e-8b7d-4c59-9e0a-5d1b7f2c4a68"
        val plan = CastStreamPlanner.plan(
            rawUrl = proxy,
            sourceType = SourceType.DISPATCHARR,
            isLive = true,
            title = "Example NBC 2",
            logoUrl = "http://192.168.1.50:9191/api/channels/logos/9001/cache/",
            allowPrivateLan = true,
        )
        val ready = plan as? CastPlanResult.Ready
        assertNotNull("Dispatcharr channel must be castable, got $plan", ready)
        assertEquals(proxy, ready!!.payload.url)
        assertEquals("video/mp2t", ready.payload.contentType)
        // Chromecast never receives a private-LAN logo.
        assertEquals("", ready.payload.artworkUrl)

        val xc = "http://192.168.1.50:9191/live/exampleuser/examplepass/42"
        val xcPlan = CastStreamPlanner.plan(
            rawUrl = xc,
            sourceType = SourceType.DISPATCHARR,
            isLive = true,
            title = "Example Sports",
            allowPrivateLan = true,
        ) as? CastPlanResult.Ready
        assertNotNull(xcPlan)
        assertEquals(xc, xcPlan!!.payload.url)
    }

    @Test
    fun dispatcharrContentTypeHonoursExplicitHints() {
        assertEquals(
            "application/x-mpegURL",
            CastStreamPlanner.inferContentTypeForSource("http://192.168.1.50:9191/hls/master.m3u8", true, SourceType.DISPATCHARR),
        )
        assertEquals(
            "video/mp2t",
            CastStreamPlanner.inferContentTypeForSource("http://192.168.1.50:9191/proxy/ts/stream/x", true, SourceType.DISPATCHARR),
        )
        // Other source types keep the generic live guess.
        assertEquals(
            "application/x-mpegURL",
            CastStreamPlanner.inferContentTypeForSource("https://streams.example.com/live/42", true, SourceType.M3U_PLAYLIST),
        )
    }
}
