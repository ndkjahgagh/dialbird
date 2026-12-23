package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.player.MultiViewBudgetPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sanitized fixtures only. */
class DispatcharrLanScopeTest {
    private val base = "http://192.168.1.50:9191"
    private val uuid = "3e5a7c9b-1d2f-4a6b-8c0d-2e4f6a8b0c1d"
    private val pin = LanArtworkOriginPolicy.Pin("192.168.1.50", 9191)

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @Test
    fun lanSourceOriginsIncludeDispatcharrUrl() {
        val origins = LanArtworkOriginPolicy.lanSourceOrigins(
            listOf(SourceSecrets(dispatcharrUrl = base), SourceSecrets(dispatcharrUrl = "https://tv.example.com")),
        )
        assertEquals(setOf(pin), origins)
    }

    @Test
    fun sourceScopedLogoSanitizer() {
        val logo = "$base/api/channels/logos/9001/cache/"
        assertEquals(logo, StreamUrlResolver.sanitizeSourceScopedLogoUrl(logo, pin))
        assertEquals("", StreamUrlResolver.sanitizeSourceScopedLogoUrl(logo, null))
        assertEquals("", StreamUrlResolver.sanitizeSourceScopedLogoUrl("http://192.168.1.50:8080/api/channels/logos/9001/cache/", pin))
        assertEquals("", StreamUrlResolver.sanitizeSourceScopedLogoUrl("http://192.168.1.51:9191/api/channels/logos/9001/cache/", pin))
        assertEquals("", StreamUrlResolver.sanitizeSourceScopedLogoUrl("$logo?token=abcdef123456", pin))
        assertEquals("", StreamUrlResolver.sanitizeSourceScopedLogoUrl("http://user:pw@192.168.1.50:9191/logo.png", pin))
        assertEquals(
            "https://logos.example.com/a.png",
            StreamUrlResolver.sanitizeSourceScopedLogoUrl("https://logos.example.com/a.png", pin),
        )
    }

    @Test
    fun privateLanScopeAndSecretSanitizing() {
        assertTrue(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, SourceSecrets(dispatcharrUrl = base)))
        assertFalse(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, SourceSecrets(dispatcharrUrl = "https://tv.example.com")))
        assertFalse(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, SourceSecrets(dispatcharrUrl = base)))
        assertTrue(StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceSecrets(dispatcharrUrl = base)))
        assertTrue(StreamUrlResolver.isSourceConfiguredOverHttp(SourceSecrets(dispatcharrUrl = base)))

        val messy = SourceSecrets(
            playlistUrl = "http://x.example/list.m3u",
            epgUrl = "http://x.example/epg.xml",
            xtreamBaseUrl = "http://x.example",
            discoveredEpgUrls = listOf("http://x.example/e.xml"),
            exportHeaderName = "X-Key",
            exportHeaderValue = "v",
            xtreamUsername = "exampleuser",
            xtreamPassword = "examplepass",
            configuredMaxConnections = 3,
            streamStorageKey = "k",
            hdhomerunHost = "192.168.1.40",
            dispatcharrUrl = base,
            dispatcharrProfile = "Kids",
        )
        val dsp = StreamUrlResolver.sanitizeSecretsForSourceType(SourceType.DISPATCHARR, messy)
        assertEquals("", dsp.playlistUrl)
        assertEquals("", dsp.epgUrl)
        assertEquals("", dsp.xtreamBaseUrl)
        assertEquals("", dsp.hdhomerunHost)
        assertEquals(emptyList<String>(), dsp.discoveredEpgUrls)
        assertEquals("", dsp.exportHeaderValue)
        assertEquals("exampleuser", dsp.xtreamUsername)
        assertEquals("examplepass", dsp.xtreamPassword)
        assertEquals(3, dsp.configuredMaxConnections)
        assertEquals("k", dsp.streamStorageKey)
        assertEquals(base, dsp.dispatcharrUrl)
        assertEquals("Kids", dsp.dispatcharrProfile)
        for (other in listOf(SourceType.M3U_PLAYLIST, SourceType.XTREAM, SourceType.STALKER, SourceType.HDHOMERUN)) {
            val s = StreamUrlResolver.sanitizeSecretsForSourceType(other, messy)
            assertEquals("", s.dispatcharrUrl)
            assertEquals("", s.dispatcharrProfile)
        }
    }

    @Test
    fun strictHttpsExemptsOnlyConfiguredDispatcharrProxyUrls() {
        val proxyUrl = "$base/proxy/ts/stream/$uuid"
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport(proxyUrl, enforceHttpsOnlySecrets = true))

        StreamUrlResolver.updateActiveConfiguredSecrets(
            listOf(SourceSecrets(dispatcharrUrl = base, xtreamUsername = "exampleuser", xtreamPassword = "examplepass1")),
        )
        assertTrue(StreamUrlResolver.isSafePlaybackOrProviderTransport(proxyUrl, enforceHttpsOnlySecrets = true))
        assertTrue(StreamUrlResolver.isSafePlaybackOrProviderTransport("$proxyUrl?output_format=mpegts", enforceHttpsOnlySecrets = true))
        // Unconfigured host / port: still treated as an opaque token.
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://192.168.1.51:9191/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://192.168.1.50:9192/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        // Known secret, userinfo or a credential query still blocks.
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("$base/examplepass1/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("$proxyUrl?password=abcdef", enforceHttpsOnlySecrets = true))
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("http://u:p@192.168.1.50:9191/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))
        // XC stream URLs carry credentials and stay blocked over cleartext in strict mode.
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("$base/live/exampleuser/examplepass1/42", enforceHttpsOnlySecrets = true))
        // Another opaque segment elsewhere in the path is not exempt.
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport("$base/a1b2c3d4e5f6a7b8c9d0/proxy/ts/stream/$uuid", enforceHttpsOnlySecrets = true))

        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.updateActiveConfiguredSecrets(emptyList())
        assertFalse(StreamUrlResolver.isSafePlaybackOrProviderTransport(proxyUrl, enforceHttpsOnlySecrets = true))
    }

    @Test
    fun epgUrlIsAlwaysDerived() {
        val source = PlaylistSourceEntity(id = "d", name = "d", sourceType = "DISPATCHARR", classificationMode = "CURATED_PASSTHROUGH")
        val secrets = SourceSecrets(
            dispatcharrUrl = base,
            dispatcharrProfile = "Kids",
            epgUrl = "http://other.example/epg.xml",
            discoveredEpgUrls = listOf("http://other.example/e2.xml"),
        )
        assertEquals(listOf("$base/output/epg/Kids"), StreamUrlResolver.resolveAllEffectiveEpgUrls(source, secrets))
        assertEquals("$base/output/epg/Kids", StreamUrlResolver.resolveEffectiveEpgUrlAtDnsIndex(source, secrets))
        val xc = secrets.copy(xtreamUsername = "exampleuser", xtreamPassword = "examplepass")
        assertEquals(
            listOf("$base/xmltv.php?username=exampleuser&password=examplepass"),
            StreamUrlResolver.resolveAllEffectiveEpgUrls(source, xc),
        )
        assertEquals(emptyList<String>(), StreamUrlResolver.resolveAllEffectiveEpgUrls(source, SourceSecrets()))
    }

    @Test
    fun multiViewGroupsSourcesOnOneDispatcharr() {
        val a = PlaylistSourceEntity(id = "a", name = "a", sourceType = "DISPATCHARR", classificationMode = "CURATED_PASSTHROUGH")
        val b = a.copy(id = "b")
        val c = a.copy(id = "c")
        val secrets = mapOf(
            "a" to SourceSecrets(dispatcharrUrl = base),
            "b" to SourceSecrets(dispatcharrUrl = base, dispatcharrProfile = "Kids"),
            "c" to SourceSecrets(dispatcharrUrl = "http://192.168.1.60:9191"),
        )
        val groups = MultiViewBudgetPolicy.groupAccounts(listOf(a, b, c)) { secrets.getValue(it) }
        assertEquals(groups["a"], groups["b"])
        assertEquals("c", groups["c"])
    }
}
