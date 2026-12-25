package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sanitized fixtures only (fake LAN host 192.168.1.50:9191, fake channel UUIDs). */
class DispatcharrUrlsTest {
    private val base = "http://192.168.1.50:9191"
    private val uuid = "5f0c2a7e-91b3-4d6a-8e21-3c7b9d0f4a12"

    @Test
    fun normalizeBaseUrlAcceptsCommonInputs() {
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("192.168.1.50:9191")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("  HTTP://192.168.1.50:9191  ")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/hdhr/discover.json")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/hdhr/Kids/lineup.json")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/api/core/version/")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/output/epg")?.baseUrl)
        assertEquals(base, DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/player_api.php?username=a&password=b")?.baseUrl)
        assertEquals("http://dispatcharr.local:9191", DispatcharrUrls.normalizeBaseUrl("Dispatcharr.LOCAL:9191")?.baseUrl)

        val withProfile = DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/output/m3u/Kids%20TV")
        assertEquals(base, withProfile?.baseUrl)
        assertEquals("Kids TV", withProfile?.profileFromPath)
        assertEquals("", DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/output/m3u")?.profileFromPath)

        val prefixed = DispatcharrUrls.normalizeBaseUrl("https://tv.example.com/dispatcharr/get.php?username=a&password=b")
        assertEquals("https://tv.example.com/dispatcharr", prefixed?.baseUrl)
        assertEquals("https://tv.example.com", DispatcharrUrls.normalizeBaseUrl("https://tv.example.com:443/")?.baseUrl)
    }

    @Test
    fun normalizeBaseUrlRejectsUnsafeInputs() {
        assertNull(DispatcharrUrls.normalizeBaseUrl(""))
        assertNull(DispatcharrUrls.normalizeBaseUrl("http://user:pass@192.168.1.50:9191"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("user@192.168.1.50:9191"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("ftp://192.168.1.50:9191"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("http://169.254.169.254/"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("http://localhost:9191"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/#frag"))
        assertNull(DispatcharrUrls.normalizeBaseUrl("http://192.168.1.50:9191/a b"))
    }

    @Test
    fun outputUrlsForNoAuthProfileAndXc() {
        val plain = DispatcharrConfig(baseUrl = base)
        assertEquals("$base/output/m3u", DispatcharrUrls.playlistUrl(plain))
        assertEquals("$base/output/epg", DispatcharrUrls.epgUrl(plain))
        assertEquals("$base/hdhr/discover.json", DispatcharrUrls.discoverUrl(plain))
        assertEquals("$base/api/core/version/", DispatcharrUrls.versionUrl(plain))

        val profile = DispatcharrConfig(baseUrl = base, profile = "Kids TV/1")
        assertEquals("$base/output/m3u/Kids%20TV%2F1", DispatcharrUrls.playlistUrl(profile))
        assertEquals("$base/output/epg/Kids%20TV%2F1", DispatcharrUrls.epgUrl(profile))
        assertEquals("$base/hdhr/Kids%20TV%2F1/discover.json", DispatcharrUrls.discoverUrl(profile))

        val xc = DispatcharrConfig(baseUrl = base, profile = "Ignored", username = "example user", password = "p&ss=1")
        assertTrue(xc.usesXcAuth)
        val playlistParsed = DispatcharrUrls.playlistUrl(xc).toHttpUrl()
        assertEquals("http", playlistParsed.scheme)
        assertEquals("192.168.1.50", playlistParsed.host)
        assertEquals(9191, playlistParsed.port)
        assertEquals("/get.php", playlistParsed.encodedPath)
        assertEquals(setOf("username", "password"), playlistParsed.queryParameterNames)
        assertEquals("example user", playlistParsed.queryParameter("username"))
        assertEquals("p&ss=1", playlistParsed.queryParameter("password"))
        assertEquals("username=example%20user", playlistParsed.encodedQuery?.substringBefore('&'))
        assertEquals("password=p%26ss%3D1", playlistParsed.encodedQuery?.substringAfter('&'))

        val epgParsed = DispatcharrUrls.epgUrl(xc).toHttpUrl()
        assertEquals("/xmltv.php", epgParsed.encodedPath)
        assertEquals(setOf("username", "password"), epgParsed.queryParameterNames)
        assertEquals("example user", epgParsed.queryParameter("username"))
        assertEquals("p&ss=1", epgParsed.queryParameter("password"))
        assertEquals("username=example%20user&password=p%26ss%3D1", epgParsed.encodedQuery)
        assertEquals("$base/hdhr/discover.json", DispatcharrUrls.discoverUrl(xc))

        val prefixed = DispatcharrConfig(baseUrl = "https://tv.example.com/dispatcharr")
        assertEquals("https://tv.example.com/dispatcharr/output/m3u", DispatcharrUrls.playlistUrl(prefixed))
        assertEquals("https://tv.example.com/dispatcharr/api/core/version/", DispatcharrUrls.versionUrl(prefixed))
    }

    @Test
    fun configFromSecretsUsesXtreamFieldsAndPathProfile() {
        assertNull(DispatcharrConfig.fromSecrets(SourceSecrets()))
        assertNull(DispatcharrConfig.fromSecrets(SourceSecrets(dispatcharrUrl = "ftp://x")))
        val cfg = DispatcharrConfig.fromSecrets(
            SourceSecrets(
                dispatcharrUrl = "http://192.168.1.50:9191/output/m3u/Sports",
                xtreamUsername = "exampleuser",
                xtreamPassword = "examplepass",
            ),
        )
        assertNotNull(cfg)
        assertEquals(base, cfg!!.baseUrl)
        assertEquals("Sports", cfg.profile)
        assertTrue(cfg.usesXcAuth)
        assertFalse(cfg.toString().contains("examplepass"))
        assertFalse(DispatcharrConfig(baseUrl = base, username = "only-user").usesXcAuth)
    }

    @Test
    fun channelKeysFromStreamUrls() {
        assertEquals(uuid, DispatcharrUrls.channelKeyFromStreamUrl("$base/proxy/ts/stream/$uuid"))
        assertEquals(uuid, DispatcharrUrls.channelKeyFromStreamUrl("https://tv.example.com/prefix/proxy/ts/stream/${uuid.uppercase()}?output_format=mpegts"))
        assertEquals("xc:42", DispatcharrUrls.channelKeyFromStreamUrl("$base/live/{{XTREAM_USER}}/{{XTREAM_PASS}}/42"))
        assertEquals("xc:42", DispatcharrUrls.channelKeyFromStreamUrl("$base/live/exampleuser/examplepass/42.ts"))
        assertNull(DispatcharrUrls.channelKeyFromStreamUrl("$base/some/other/path"))
        assertNull(DispatcharrUrls.channelKeyFromStreamUrl(""))
    }

    @Test
    fun originAndProxyPathChecks() {
        val cfg = DispatcharrConfig(baseUrl = "https://tv.example.com/dispatcharr")
        // Scheme-aware exact origin check (P2-38 / APP-P2-10): http:// downgrade is NOT exact token origin as https://
        assertFalse(DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, "http://tv.example.com/proxy/ts/stream/$uuid"))
        assertTrue(DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, "https://TV.example.com:443/x"))
        assertFalse(DispatcharrUrls.isExactTokenOrigin(cfg.baseUrl, "http://tv.example.com:8080/x"))
        // Reverse-proxied HTTPS base accepts default-port HTTP M3U entries for upgradeToBaseScheme
        assertTrue(DispatcharrUrls.isSameOrigin(cfg, "http://tv.example.com/proxy/ts/stream/$uuid".toParsedHttpUrlOrNull()!!))
        assertEquals(
            "https://tv.example.com/proxy/ts/stream/$uuid",
            DispatcharrUrls.upgradeToBaseScheme(cfg, "http://tv.example.com/proxy/ts/stream/$uuid"),
        )
        val lan = DispatcharrConfig(baseUrl = base)
        assertTrue(DispatcharrUrls.isSameOrigin(lan, "http://192.168.1.50:9191/proxy/ts/stream/$uuid".toParsedHttpUrlOrNull()!!))
        assertFalse(DispatcharrUrls.isSameOrigin(lan, "http://192.168.1.51:9191/proxy/ts/stream/$uuid".toParsedHttpUrlOrNull()!!))
        assertFalse(DispatcharrUrls.isSameOrigin(lan, "http://192.168.1.50:9192/proxy/ts/stream/$uuid".toParsedHttpUrlOrNull()!!))

        assertTrue(DispatcharrUrls.isDispatcharrProxyStreamPath("$base/proxy/ts/stream/$uuid".toParsedHttpUrlOrNull()!!))
        assertTrue(DispatcharrUrls.isDispatcharrProxyStreamPath("$base/prefix/proxy/ts/stream/$uuid/".toParsedHttpUrlOrNull()!!))
        assertFalse(DispatcharrUrls.isDispatcharrProxyStreamPath("$base/proxy/ts/stream/abcdef0123456789abcdef".toParsedHttpUrlOrNull()!!))
        assertFalse(DispatcharrUrls.isDispatcharrProxyStreamPath("$base/proxy/hls/stream/$uuid".toParsedHttpUrlOrNull()!!))
    }

    @Test
    fun looksLikeDispatcharrMatchesFriendlyName() {
        assertTrue(DispatcharrUrls.looksLikeDispatcharr("Dispatcharr HDHomeRun"))
        assertTrue(DispatcharrUrls.looksLikeDispatcharr("my DISPATCHARR box"))
        assertFalse(DispatcharrUrls.looksLikeDispatcharr("HDHomeRun FLEX 4K"))
    }
}
