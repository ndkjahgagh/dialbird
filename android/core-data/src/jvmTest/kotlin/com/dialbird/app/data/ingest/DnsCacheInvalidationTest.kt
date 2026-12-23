package com.dialbird.app.data.ingest

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import okhttp3.Dns
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.UnknownHostException

class DnsCacheInvalidationTest {
    private val clientResolvers: Map<String, Dns> = mapOf(
        "provider" to IptvHttpClient.sharedBaseClient.dns,
        "artwork" to IptvHttpClient.createArtworkHttpClient().dns,
        "playback" to OriginBoundPlaybackProxy.guardedDns,
    )

    // An IP literal resolves without network traffic, yet still goes through the positive cache.
    private val resolvableHost = "93.184.216.34"

    // A label over 63 characters fails in the local resolver without a query.
    private val unresolvableHost = "x".repeat(64) + ".invalid"

    @Before
    fun useSystemDns() = IptvHttpClient.configureDoh(enabled = false)

    @Test
    fun networkChangeDropsResolvedAddressesFromEveryClient() {
        for ((name, dns) in clientResolvers) {
            val first = dns.lookup(resolvableHost)
            assertSame("$name must serve the cached answer", first, dns.lookup(resolvableHost))

            IptvHttpClient.clearNegativeDnsCache()
            assertSame("$name must keep addresses on a negative-only flush", first, dns.lookup(resolvableHost))

            IptvHttpClient.clearDnsCaches()
            assertNotSame("$name must resolve again after a network change", first, dns.lookup(resolvableHost))
        }
    }

    @Test
    fun bothFlushesDropFailedLookupsFromEveryClient() {
        val flushes = listOf<() -> Unit>(
            { IptvHttpClient.clearNegativeDnsCache() },
            { IptvHttpClient.clearDnsCaches() },
        )
        for ((name, dns) in clientResolvers) {
            for (flush in flushes) {
                flush()
                assertFalse("$name must start from a real lookup", failsFromCache(dns))
                assertTrue("$name must cache the failure", failsFromCache(dns))
                flush()
                assertFalse("$name must retry the lookup after the flush", failsFromCache(dns))
            }
        }
    }

    private fun failsFromCache(dns: Dns): Boolean =
        assertThrows(UnknownHostException::class.java) { dns.lookup(unresolvableHost) }
            .message.orEmpty().contains("Cached NXDOMAIN")
}
