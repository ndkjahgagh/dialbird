package com.dialbird.app.data.ingest

import com.dialbird.app.closeForTest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
        val sub2 = DispatcharrDvrClient.computeDestinationBindingKey("https://A.example.com:443/Dispatcharr")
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
            assertTrue(DispatcharrUrls.playlistUrl(xc).contains("username=fixture"))
            assertEquals("$base/xmltv.php", DispatcharrUrls.epgUrl(xc).substringBefore('?'))
            assertTrue(DispatcharrUrls.epgUrl(xc).contains("username=fixture"))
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

    @Test
    fun reconciler_threeTierMatchingAndAmbiguity() {
        val base = 1_800_000_000L
        val r1 = DispatcharrServerRecording(
            id = 1L,
            channelId = 7,
            channelName = "Ch 7",
            title = "Evening News",
            startEpochSec = base,
            endEpochSec = base + 3600L,
            status = DispatcharrRecordingStatus.SCHEDULED,
            clientRequestId = "req-1",
        )
        val r2 = r1.copy(id = 2L, clientRequestId = "req-2", startEpochSec = base + 20L)

        // Tier 1: exact clientRequestId wins even when multiple recordings exist.
        val t1 = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1, r2), channelId = 7, startEpochSec = base + 5L, endEpochSec = base + 3600L, title = "Renamed", clientRequestId = "req-2",
        )
        assertTrue(t1 is DispatcharrDvrReconciler.ReconcileResult.Matched && t1.tier == 1 && t1.recording.id == 2L)

        // Tier 2: exact window match preserves renamed title.
        val t2 = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1), channelId = 7, startEpochSec = base, endEpochSec = base + 3600L, title = "Renamed",
        )
        assertTrue(t2 is DispatcharrDvrReconciler.ReconcileResult.Matched && t2.tier == 2 && t2.recording.id == 1L)

        // Tier 3: bounded -15s..+30s drift/clamp matches; -16s and +31s are rejected.
        val t3Ok = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1.copy(startEpochSec = base + 30L)),
            channelId = 7, startEpochSec = base, endEpochSec = base + 3600L, title = "evening news",
        )
        assertTrue(t3Ok is DispatcharrDvrReconciler.ReconcileResult.Matched && t3Ok.tier == 3)
        val t3TooLate = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1.copy(startEpochSec = base + 31L)),
            channelId = 7, startEpochSec = base, endEpochSec = base + 3600L, title = "evening news",
        )
        assertEquals(DispatcharrDvrReconciler.ReconcileResult.NotFound, t3TooLate)
        val t3TooEarly = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1.copy(startEpochSec = base - 16L)),
            channelId = 7, startEpochSec = base, endEpochSec = base + 3600L, title = "evening news",
        )
        assertEquals(DispatcharrDvrReconciler.ReconcileResult.NotFound, t3TooEarly)

        // Ambiguity when two recordings match the same clientRequestId.
        val amb = DispatcharrDvrReconciler.reconcileActiveRecording(
            listOf(r1, r2.copy(clientRequestId = "req-1")),
            channelId = 7, startEpochSec = base, endEpochSec = base + 3600L, title = "Evening News", clientRequestId = "req-1",
        )
        assertTrue(amb is DispatcharrDvrReconciler.ReconcileResult.Ambiguous && amb.candidates.size == 2)
    }

    @Test
    fun httpClient_handlesPagination401RefreshEviction500AndHtmlLoginPage() = runBlocking {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("203.0.113.42"))
        }
        val tokenCalls = AtomicInteger(0)
        var failMode = ""
        val ok = OkHttpClient.Builder()
            .dns(dns)
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val page = req.url.queryParameter("page")
                val auth = req.header("Authorization").orEmpty()
                val (code, body) = when {
                    path.endsWith("/api/accounts/token/") -> {
                        val n = tokenCalls.incrementAndGet()
                        200 to """{"access":"fresh-tok-$n"}"""
                    }
                    failMode == "500" -> 500 to """{"error":"boom"}"""
                    failMode == "html_post" && req.method == "POST" -> 200 to "<html><body>Login</body></html>"
                    path.endsWith("/api/channels/recordings/") -> when {
                        auth != "Bearer fresh-tok-1" && auth != "Bearer fresh-tok-2" -> 401 to "{}"
                        page == "2" -> 200 to """{"results":[{"id":2,"channel":7,"channel_name":"Ch 7","title":"P2","start_time":1800003600,"end_time":1800007200,"status":"scheduled"}],"next":null}"""
                        else -> 200 to """{"results":[{"id":1,"channel":7,"channel_name":"Ch 7","title":"P1","start_time":1800000000,"end_time":1800003600,"status":"scheduled"}],"next":"https://dvr.example.com/api/channels/recordings/?page=2"}"""
                    }
                    else -> 200 to "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        try {
            val client = DispatcharrDvrClient(IptvHttpClient(ok))
            val cfg = DispatcharrConfig(baseUrl = "https://dvr.example.com")
            val secrets = SourceSecrets(
                dispatcharrUrl = cfg.baseUrl,
                dispatcharrApiToken = "stale-tok",
                dispatcharrApiUsername = "u",
                dispatcharrApiPassword = "p",
            )
            var refreshed = ""
            val recs = client.listRecordings(cfg, secrets, onTokenRefreshed = { refreshed = it })
            assertEquals(listOf(1L, 2L), recs.map { it.id })
            assertEquals("fresh-tok-1", refreshed)
            assertEquals(1, tokenCalls.get())

            // Evicting with default port + export suffix must clear cached login for canonical origin.
            client.evictCachedLogins("https://DVR.example.com:443/output/m3u")
            client.listRecordings(cfg, secrets)
            assertEquals(2, tokenCalls.get())

            // 500 error propagates as DispatcharrHttpException(500).
            failMode = "500"
            try {
                client.listRecordings(cfg, secrets.copy(dispatcharrApiToken = "fresh-tok-2"))
                fail("Expected DispatcharrHttpException on 500")
            } catch (e: DispatcharrHttpException) {
                assertEquals(500, e.code)
            }

            // HTML login page on POST mutation fails closed instead of acknowledging stop.
            failMode = "html_post"
            try {
                client.stopRecording(cfg, secrets.copy(dispatcharrApiToken = "fresh-tok-2"), recordingId = 1L)
                fail("Expected IOException when proxy returns HTML login page on POST")
            } catch (_: IOException) {
                // Expected.
            }
        } finally {
            ok.closeForTest()
        }
    }
}
