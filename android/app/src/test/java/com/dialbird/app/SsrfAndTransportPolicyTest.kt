package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.IptvHttpClient
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

class SsrfAndTransportPolicyTest {

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    @Test
    fun cachedDns_blocksSpecialMetadataAndIpv4MappedLoopback_andSortsIpv4First() {
        val fakeUpstream = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "rebind-loopback.example" -> listOf(ip("127.0.0.1"))
                "rebind-meta.example" -> listOf(ip("169.254.169.254"))
                "rebind-ali.example" -> listOf(ip("100.100.100.200"))
                "rebind-aws6.example" -> listOf(ip("fd00:ec2::254"))
                "rebind-v4map.example" -> listOf(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)))
                "dualstack.example" -> listOf(ip("2001:4860:4860::8888"), ip("93.184.216.34"))
                else -> throw UnknownHostException(hostname)
            }
        }
        val dns = IptvHttpClient.CachedIpv4FirstDns(fakeUpstream)

        for (blocked in listOf(
            "rebind-loopback.example",
            "rebind-meta.example",
            "rebind-ali.example",
            "rebind-aws6.example",
            "rebind-v4map.example",
            "localhost",
            "169.254.169.254",
        )) {
            try {
                dns.lookup(blocked)
                fail("Expected UnknownHostException for $blocked")
            } catch (_: UnknownHostException) {
                // expected
            }
        }

        val ordered = dns.lookup("dualstack.example")
        assertEquals(2, ordered.size)
        assertEquals("93.184.216.34", ordered[0].hostAddress)
    }

    @Test
    fun safeHostString_blocksIntegerHexOctalAndIpv6Bypasses() {
        assertFalse(StreamUrlResolver.isSafeHostString("localhost."))
        assertFalse(StreamUrlResolver.isSafeHostString("[::1]"))
        assertFalse(StreamUrlResolver.isSafeHostString("2852039166")) // 169.254.169.254 decimal
        assertFalse(StreamUrlResolver.isSafeHostString("0xa9fea9fe")) // 169.254.169.254 hex
        assertFalse(StreamUrlResolver.isSafeHostString("0177.0.0.1")) // 127.0.0.1 octal
        assertFalse(StreamUrlResolver.isSafeHostString("fd00:ec2::254"))
        assertTrue(StreamUrlResolver.isSafeHostString("93.184.216.34"))
        assertTrue(StreamUrlResolver.isSafeHostString("192.168.1.42"))
    }

    @Test
    fun safeRedirectInterceptor_blocksPublicToLanAndDnsRebindingRedirects() {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "public.example.com" -> listOf(ip("93.184.216.34"))
                "lan-target.example.com" -> listOf(ip("192.168.1.1"))
                "ula-target.example.com" -> listOf(ip("fd12:3456::1"))
                "cgnat-target.example.com" -> listOf(ip("100.64.0.10"))
                "192.168.1.50" -> listOf(ip("192.168.1.50"))
                else -> throw UnknownHostException(hostname)
            }
        }

        fun clientReturningRedirect(
            location: String,
            allowPrivateLan: Boolean = true,
            blockHttpsToHttpDowngrade: Boolean = false,
            onFinalRequest: ((Request) -> Unit)? = null,
        ) =
            IptvHttpClient.createGuardedClient(
                upstreamDns = fakeDns,
                activeSecretsProvider = { setOf("topSecretPass123") },
                httpsOnlySecretsProvider = { setOf("topSecretPass123") },
                defaultAllowPrivateLan = allowPrivateLan,
                blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
            ).newBuilder().addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host == "public.example.com" && req.url.encodedPath == "/live/start") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", location)
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else if (req.url.host == "public.example.com" && req.url.encodedPath == "/playlist.m3u") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", location)
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    onFinalRequest?.invoke(req)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }.build()

        // 1. Public host redirecting to RFC1918 LAN IP
        try {
            clientReturningRedirect("http://lan-target.example.com/admin").newCall(
                Request.Builder().url("https://public.example.com/playlist.m3u").build()
            ).execute()
            fail("Expected cross-zone redirect to LAN to fail")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-zone", ignoreCase = true))
        }

        // 2. Public host redirecting to IPv6 ULA
        try {
            clientReturningRedirect("http://ula-target.example.com/router").newCall(
                Request.Builder().url("https://public.example.com/playlist.m3u").build()
            ).execute()
            fail("Expected cross-zone redirect to IPv6 ULA to fail")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-zone", ignoreCase = true))
        }

        // 3. Public host redirecting to CGNAT 100.64.0.0/10
        try {
            clientReturningRedirect("http://cgnat-target.example.com/internal").newCall(
                Request.Builder().url("https://public.example.com/playlist.m3u").build()
            ).execute()
            fail("Expected cross-zone redirect to CGNAT to fail")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-zone", ignoreCase = true))
        }

        // 4. Image/public-only client (`defaultAllowPrivateLan = false`) rejects direct LAN IP
        try {
            clientReturningRedirect("", allowPrivateLan = false).newCall(
                Request.Builder().url("http://192.168.1.50/logo.png").build()
            ).execute()
            fail("Expected public-only client to reject private LAN IP")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("private LAN", ignoreCase = true))
        }

        // 5. Default IPTV mode allows HTTPS -> HTTP edge stream redirect while stripping sensitive headers
        var observedFinalReq: Request? = null
        clientReturningRedirect(
            location = "http://public.example.com/live/stream.ts?token=topSecretPass123",
            blockHttpsToHttpDowngrade = false,
            onFinalRequest = { observedFinalReq = it },
        ).newCall(
            Request.Builder()
                .url("https://public.example.com/live/start?token=topSecretPass123")
                .header("Authorization", "Bearer should-be-stripped")
                .header("Cookie", "session=secret")
                .header("User-Agent", "DialbirdTest/1.0")
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("http", observedFinalReq?.url?.scheme)
        assertEquals(null, observedFinalReq?.header("Authorization"))
        assertEquals(null, observedFinalReq?.header("Cookie"))
        assertEquals("DialbirdTest/1.0", observedFinalReq?.header("User-Agent"))

        // 6. Strict opt-in mode (`blockHttpsToHttpDowngrade = true`) throws CredentialTransportException
        try {
            clientReturningRedirect(
                location = "http://public.example.com/live/stream.ts?token=topSecretPass123",
                blockHttpsToHttpDowngrade = true,
            ).newCall(
                Request.Builder().url("https://public.example.com/live/start?token=topSecretPass123").build()
            ).execute()
            fail("Expected strict HTTPS -> HTTP credential downgrade to fail")
        } catch (e: IOException) {
            assertTrue(CredentialTransportException.find(e) != null)
        }
    }

    @Test
    fun perEndpointHttpAllowance_doesNotDowngradeHttpsPrimarySecret() {
        val mixedSource = SourceSecrets(
            xtreamBaseUrl = "https://secure-panel.example.com",
            xtreamBackupBaseUrl = "http://http-backup.example.com",
            epgUrl = "http://http-epg.example.com/xmltv.php?username=secureUser&password=ultraSecretHttpsPassword",
            xtreamUsername = "secureUser",
            xtreamPassword = "ultraSecretHttpsPassword",
        )
        val secondaryHttpSource = SourceSecrets(
            playlistUrl = "http://other-http.example.com/get.php?username=secureUser&password=ultraSecretHttpsPassword",
        )
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(mixedSource, secondaryHttpSource))
        try {
            val httpsOnly = StreamUrlResolver.httpsOnlyConfiguredSecrets()
            assertTrue("ultraSecretHttpsPassword" in httpsOnly)
            // Default IPTV playback allows provider HTTP backup/edge mirrors while strict mode blocks HTTPS-only secret reuse
            assertTrue(
                StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    "http://http-backup.example.com/live/secureUser/ultraSecretHttpsPassword/101.ts",
                    httpsOnly,
                )
            )
            assertFalse(
                StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    "http://http-backup.example.com/live/secureUser/ultraSecretHttpsPassword/101.ts",
                    httpsOnly,
                    enforceHttpsOnlySecrets = true,
                )
            )
            // Credential-free public HTTP stream remains allowed
            assertTrue(
                StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    "http://cdn.example.com/hls/public/index.m3u8",
                    httpsOnly,
                )
            )
        } finally {
            StreamUrlResolver.updateActiveConfiguredSecrets(emptyList())
        }
    }

    @Test
    fun mixedRrsetAndLanOnlyPolicy_blockCrossZoneRedirectsAndPublicTargets() {
        val fakeDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = when (hostname) {
                "mixed.example.com" -> listOf(ip("192.168.1.20"), ip("93.184.216.34"))
                "lan-only.example.com" -> listOf(ip("192.168.1.42"))
                "public.example.com" -> listOf(ip("93.184.216.34"))
                else -> throw UnknownHostException(hostname)
            }
        }

        fun clientForRedirect(location: String) = IptvHttpClient.createGuardedClient(
            upstreamDns = fakeDns,
            defaultAllowPrivateLan = true,
        ).newBuilder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.host == "mixed.example.com" || req.url.host == "lan-only.example.com") {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", location)
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }.build()

        // Mixed public+LAN initial RRset is treated as public-capable, so redirecting to a LAN host is blocked
        try {
            clientForRedirect("http://lan-only.example.com/admin").newCall(
                Request.Builder().url("https://mixed.example.com/start").build()
            ).execute()
            fail("Expected mixed RRset -> LAN redirect to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-zone", ignoreCase = true))
        }

        // lanOnly policy rejects direct public targets and LAN -> public redirects (HDHomeRun hardening)
        val lanOnlyTag = IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = true)
        try {
            clientForRedirect("").newCall(
                Request.Builder()
                    .url("http://public.example.com/discover.json")
                    .tag(IptvHttpClient.OriginZonePolicy::class.java, lanOnlyTag)
                    .build()
            ).execute()
            fail("Expected lanOnly request to public host to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("private LAN", ignoreCase = true))
        }

        try {
            clientForRedirect("http://public.example.com/lineup.json").newCall(
                Request.Builder()
                    .url("http://lan-only.example.com/discover.json")
                    .tag(IptvHttpClient.OriginZonePolicy::class.java, lanOnlyTag)
                    .build()
            ).execute()
            fail("Expected lanOnly LAN -> public redirect to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("private LAN", ignoreCase = true))
        }
    }

    @Test
    fun shortQueryCredsOpaqueTokensAndColdProcessXtreamGuard_blockPlaintextLeaks() {
        val m3uSecret = SourceSecrets(
            playlistUrl = "https://cdn.example.com/a1b2c3d4e5f60718293a/playlist.m3u?u=myuser&p=s3cretPass",
            epgUrl = "https://panel.example.com/live/alice/shortPw/12345.ts",
        )
        val nonXtreamThreeSeg = SourceSecrets(
            playlistUrl = "https://public.example.com/channels/us/playlist.m3u",
        )
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(m3uSecret, nonXtreamThreeSeg))
        try {
            val httpsOnly = StreamUrlResolver.httpsOnlyConfiguredSecrets()
            assertTrue("myuser" in httpsOnly)
            assertTrue("s3cretPass" in httpsOnly)
            assertTrue("a1b2c3d4e5f60718293a" in httpsOnly)
            assertTrue("alice" in httpsOnly)
            assertTrue("shortPw" in httpsOnly)
            // Ordinary non-Xtream 3-segment paths must not pollute secrets
            assertFalse("channels" in httpsOnly)
            assertFalse("us" in httpsOnly)
            assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/get?u=alice&p=pass123"))
            assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/get?p=secretTok9"))
            // Resolution query param ?p=1080p must NOT be falsely rejected as a password
            assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/hls/live.m3u8?p=1080p"))
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
        // Default IPTV playback works in cold background workers while strict mode fails closed before hydration
        assertTrue(
            StreamUrlResolver.isSafePlaybackOrProviderTransport(
                "http://panel.example.com/live/alice/pass123/456.ts",
                emptyList(),
            )
        )
        assertFalse(
            StreamUrlResolver.isSafePlaybackOrProviderTransport(
                "http://panel.example.com/live/alice/pass123/456.ts",
                emptyList(),
                enforceHttpsOnlySecrets = true,
            )
        )
    }

    @Test
    fun streamFieldCipher_invalidKeyThrowsIoExceptionInsteadOfIllegalArgument() {
        try {
            com.dialbird.app.data.config.StreamFieldCipher.open(
                "${com.dialbird.app.data.config.StreamFieldCipher.PREFIX}invalid",
                SourceSecrets(streamStorageKey = ""),
            )
            fail("Expected IOException on empty StreamFieldCipher key")
        } catch (_: IOException) {
            // expected
        }
    }
}
