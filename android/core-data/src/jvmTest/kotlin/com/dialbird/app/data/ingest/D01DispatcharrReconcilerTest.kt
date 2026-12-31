package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 2 permanent regression tests for D01-data:
 * - Deterministic, credential-free [DispatcharrDvrClient.computeDestinationBindingKey] normalization & separation.
 * - Permanent asserting conversion of the `RecheckDispatcharrRoutes` route/origin/policy diagnostic probe.
 */
class D01DispatcharrReconcilerTest {
    private val sha256HexRe = Regex("^[0-9a-f]{64}$")

    @Test
    fun destinationBindingKey_normalizesCosmeticUrlDifferencesToSameDigest() {
        val k1 = DispatcharrDvrClient.computeDestinationBindingKey("https://A.example.com/")
        val k2 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com:443")
        val k3 = DispatcharrDvrClient.computeDestinationBindingKey("HTTPS://a.example.com:443///")
        val k4 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com/output/m3u")

        assertTrue("Expected 64-char lowercase SHA-256 hex digest", sha256HexRe.matches(k1))
        assertEquals(k1, k2)
        assertEquals(k1, k3)
        assertEquals(k1, k4)

        val lan1 = DispatcharrDvrClient.computeDestinationBindingKey("http://192.168.1.50:80/")
        val lan2 = DispatcharrDvrClient.computeDestinationBindingKey("http://192.168.1.50")
        val lan3 = DispatcharrDvrClient.computeDestinationBindingKey("192.168.1.50")
        assertTrue(sha256HexRe.matches(lan1))
        assertEquals(lan1, lan2)
        assertEquals(lan1, lan3)

        val sub1 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com/dispatcharr/")
        val sub2 = DispatcharrDvrClient.computeDestinationBindingKey("https://A.example.com:443/dispatcharr")
        val sub3 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com/dispatcharr/output/epg")
        assertEquals(sub1, sub2)
        assertEquals(sub1, sub3)

        // Account and profile normalization equivalence (including profile extracted from export path).
        val acc1 = DispatcharrDvrClient.computeDestinationBindingKey(
            baseUrl = "http://192.168.1.50:9191/",
            accountIdentity = "Alice",
            profileId = "Sports",
        )
        val acc2 = DispatcharrDvrClient.computeDestinationBindingKey(
            baseUrl = "http://192.168.1.50:9191/output/m3u/Sports",
            accountIdentity = " alice ",
            profileId = "",
        )
        assertEquals(acc1, acc2)
    }

    @Test
    fun destinationBindingKey_separatesDistinctHostsPortsSchemesPathsAccountsAndProfiles() {
        val hostA = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com")
        val hostB = DispatcharrDvrClient.computeDestinationBindingKey("https://b.example.com")
        assertNotEquals("Different hosts must yield distinct binding keys", hostA, hostB)

        val lanA = DispatcharrDvrClient.computeDestinationBindingKey("http://192.168.1.50:9191")
        val lanB = DispatcharrDvrClient.computeDestinationBindingKey("http://192.168.0.50:9191")
        assertNotEquals("Different LAN IPs must yield distinct binding keys", lanA, lanB)

        val port443 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com:443")
        val port8443 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com:8443")
        assertNotEquals("Different ports must yield distinct binding keys", port443, port8443)

        val httpScheme = DispatcharrDvrClient.computeDestinationBindingKey("http://a.example.com")
        val httpsScheme = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com")
        assertNotEquals("Different schemes must yield distinct binding keys", httpScheme, httpsScheme)

        val path1 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com/dvr1")
        val path2 = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com/dvr2")
        assertNotEquals("Different base paths must yield distinct binding keys", path1, path2)

        val acctAlice = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com", accountIdentity = "alice")
        val acctBob = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com", accountIdentity = "bob")
        assertNotEquals("Different accounts must yield distinct binding keys", acctAlice, acctBob)
        assertNotEquals("Named account must differ from blank account", hostA, acctAlice)

        val profSports = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com", profileId = "sports")
        val profNews = DispatcharrDvrClient.computeDestinationBindingKey("https://a.example.com", profileId = "news")
        assertNotEquals("Different profiles must yield distinct binding keys", profSports, profNews)
        assertNotEquals("Named profile must differ from blank profile", hostA, profSports)

        // Blank or non-HTTP(S) URLs return empty string safely.
        assertEquals("", DispatcharrDvrClient.computeDestinationBindingKey(""))
        assertEquals("", DispatcharrDvrClient.computeDestinationBindingKey("   "))
        assertEquals("", DispatcharrDvrClient.computeDestinationBindingKey("ftp://a.example.com"))
    }

    @Test
    fun destinationBindingKey_stripsUserinfoQueryAndFragmentWithZeroCredentialLeakage() {
        val clean = DispatcharrDvrClient.computeDestinationBindingKey(
            baseUrl = "https://a.example.com/dispatcharr",
            accountIdentity = "dvr_user",
        )
        val withCredsAndQuery = DispatcharrDvrClient.computeDestinationBindingKey(
            baseUrl = "https://embeddedUser:TopSecretPassword99!@A.example.com:443/dispatcharr/?token=eyJhbGciOiJIUzI1NiJ9&api_key=leak_me#frag",
            accountIdentity = "dvr_user",
        )
        val withDifferentPassword = DispatcharrDvrClient.computeDestinationBindingKey(
            baseUrl = "https://otherUser:CompletelyDifferentSecret@a.example.com/dispatcharr/?token=other_secret",
            accountIdentity = "dvr_user",
        )

        assertTrue(sha256HexRe.matches(clean))
        assertEquals("Userinfo, query tokens, and fragments must not affect binding key", clean, withCredsAndQuery)
        assertEquals("Rotating credentials or query tokens must not alter binding key", clean, withDifferentPassword)

        // Binding key is an opaque SHA-256 hex digest and never embeds credentials or host strings in plaintext.
        assertFalse(withCredsAndQuery.contains("TopSecretPassword99", ignoreCase = true))
        assertFalse(withCredsAndQuery.contains("embeddedUser", ignoreCase = true))
        assertFalse(withCredsAndQuery.contains("leak_me", ignoreCase = true))
        assertFalse(withCredsAndQuery.contains("eyJhbGci", ignoreCase = true))
        assertFalse(withCredsAndQuery.contains("example.com", ignoreCase = true))
    }

    @Test
    fun recheckDispatcharrRoutes_assertsRouteShapesOriginsStrictHttpsAndBudgetPolicies() {
        val bases = listOf(
            "http://192.168.1.50:9191",
            "http://192.168.0.50:9191",
        )
        val scopes = LinkedHashSet<String>()
        val bindingKeys = LinkedHashSet<String>()

        for (base in bases) {
            val cfg = DispatcharrConfig(baseUrl = base)
            val host = base.substringAfter("://").substringBefore(':')
            val m3u = DispatcharrUrls.playlistUrl(cfg)
            val epg = DispatcharrUrls.epgUrl(cfg)
            val discovery = DispatcharrUrls.discoverUrl(cfg)

            assertEquals("$base/output/m3u", m3u)
            assertEquals("$base/output/epg", epg)
            assertEquals("$base/hdhr/discover.json", discovery)
            assertTrue(
                "All native export URLs must normalize back to $base",
                listOf(base, m3u, epg, "$base/hdhr").all { DispatcharrUrls.normalizeBaseUrl(it)?.baseUrl == base },
            )

            val xc = cfg.copy(username = "fixture", password = "fixture")
            assertEquals("$base/get.php", DispatcharrUrls.playlistUrl(xc).substringBefore('?'))
            assertEquals("$base/xmltv.php", DispatcharrUrls.epgUrl(xc).substringBefore('?'))
            assertTrue("LAN IP $host must be recognized as private LAN", StreamUrlResolver.isPrivateLanHostString(host))
            assertTrue(
                "Strict HTTPS credentials mode must block HTTP XC credentials on $base",
                DispatcharrUrls.requiresHttpsForCredentials(xc, true),
            )

            scopes.add(DispatcharrUrls.fingerprintScope(cfg))
            bindingKeys.add(DispatcharrDvrClient.computeDestinationBindingKey(base))
        }

        assertEquals("Distinct Dispatcharr addresses must produce distinct fingerprint scopes", 2, scopes.size)
        assertEquals("Distinct Dispatcharr addresses must produce distinct destination binding keys", 2, bindingKeys.size)
        assertFalse(
            "Distinct Dispatcharr addresses must NEVER share a token origin",
            DispatcharrUrls.isExactTokenOrigin(bases[0], bases[1]),
        )
        assertEquals(
            "Default Dispatcharr connection budget must remain server-managed",
            DispatcharrConnectionBudget.SERVER_MANAGED,
            DispatcharrConnectionBudget.effective(null),
        )

        // Verify HTTPS public host route policy and cross-host token header isolation.
        val httpsBase = "https://dvr.example.com:8443"
        val httpsCfg = DispatcharrConfig(baseUrl = httpsBase)
        val httpsXc = httpsCfg.copy(username = "fixture", password = "fixture")
        assertFalse(StreamUrlResolver.isPrivateLanHostString("dvr.example.com"))
        assertFalse(DispatcharrUrls.requiresHttpsForCredentials(httpsXc, true))
        assertTrue(StreamUrlResolver.isPrivateLanHostString("127.0.0.1"))

        val secrets = SourceSecrets(dispatcharrUrl = httpsBase, dispatcharrApiToken = "token_fixture_only")
        val sameOriginHeaders = DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(
            cfg = httpsCfg,
            playbackUrl = "$httpsBase/api/channels/recordings/7/file/",
            secrets = secrets,
        )
        assertEquals(mapOf("Authorization" to "Bearer token_fixture_only"), sameOriginHeaders)

        val crossOriginHeaders = DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(
            cfg = httpsCfg,
            playbackUrl = "https://other.example.invalid:8443/api/channels/recordings/7/file/",
            secrets = secrets,
        )
        assertTrue("Auth header must NEVER leak to a different host", crossOriginHeaders.isEmpty())
    }
}
