package com.dialbird.app.data.ingest

import com.dialbird.app.data.ingest.GuardedHttpExecutor.RedirectChainZone
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Per-hop rules that the Apple redirect loop applies to every 3xx response. */
class GuardedRedirectRulesTest {
    private val publicIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)
    private val lanIp = byteArrayOf(192.toByte(), 168.toByte(), 1, 50)
    private val fromPublic = RedirectChainZone(startedPublic = true, lanOnly = false, lanHost = "tv.example.com", lanPort = 443)
    private val fromLan = RedirectChainZone(startedPublic = false, lanOnly = false, lanHost = "nas.example.com", lanPort = 8096)

    private fun url(value: String) = checkNotNull(value.toParsedHttpUrlOrNull())

    private fun assertBlocked(zone: RedirectChainZone, target: String, vararg addresses: ByteArray) {
        assertFailsWith<IOException>(target) {
            GuardedHttpExecutor.zoneAfterRedirect(zone, url(target), addresses.toList())
        }
    }

    @Test
    fun publicChainCannotReachAPrivateAddressWhateverTheHostLooksLike() {
        assertBlocked(fromPublic, "http://192.168.1.50/admin", lanIp)
        assertBlocked(fromPublic, "https://cdn.example.com/video.ts", lanIp)
        assertBlocked(fromPublic, "https://cdn.example.com/video.ts", publicIp, lanIp)
        assertEquals(
            fromPublic,
            GuardedHttpExecutor.zoneAfterRedirect(fromPublic, url("https://cdn.example.com/video.ts"), listOf(publicIp)),
        )
    }

    @Test
    fun lanChainStaysOnItsOwnHostAndPort() {
        assertEquals(
            fromLan,
            GuardedHttpExecutor.zoneAfterRedirect(fromLan, url("http://NAS.example.com:8096/web/"), listOf(lanIp)),
        )
        assertBlocked(fromLan, "http://nas.example.com:2375/containers/json", lanIp)
        assertBlocked(fromLan, "http://router.example.com:8096/", lanIp)
    }

    @Test
    fun lanChainThatWentPublicCannotComeBack() {
        val left = GuardedHttpExecutor.zoneAfterRedirect(fromLan, url("https://cdn.example.com/a"), listOf(publicIp))
        assertTrue(left.leftLan)
        assertBlocked(left, "http://nas.example.com:8096/web/", lanIp)
    }

    @Test
    fun lanOnlyChainCannotLeaveTheLan() {
        assertBlocked(fromLan.copy(lanOnly = true), "https://cdn.example.com/a", publicIp)
    }

    @Test
    fun credentialsSurviveOnlyASameOriginRedirect() {
        val headers = mapOf(
            "Authorization" to "Bearer fixture",
            "cookie" to "sid=1",
            "X-Plex-Token" to "fixture",
            "User-Agent" to "Dialbird",
            "Range" to "bytes=0-",
        )
        val from = url("https://tv.example.com/start")
        val safe = setOf("User-Agent", "Range")

        assertEquals(
            headers,
            GuardedHttpExecutor.headersAfterRedirect(headers, from, url("https://tv.example.com/next"), downgradedToHttp = false),
        )
        for (target in listOf("https://cdn.example.com/a", "https://tv.example.com:8443/a", "http://tv.example.com/a")) {
            val kept = GuardedHttpExecutor.headersAfterRedirect(headers, from, url(target), downgradedToHttp = false)
            assertEquals(safe, kept.keys, target)
        }
        // A later same-origin HTTP hop of a chain that once used HTTPS is still a downgrade.
        val plain = url("http://cdn.example.com/a")
        val downgraded = GuardedHttpExecutor.headersAfterRedirect(headers, plain, plain, downgradedToHttp = true)
        assertFalse("Authorization" in downgraded)
        assertEquals(safe, downgraded.keys)
    }
}
