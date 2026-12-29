package com.dialbird.app.data.ingest

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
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

    private var prevDohEnabled: Boolean = false
    private var prevDohProviderId: String = "cloudflare"

    @Before
    fun useSystemDns() {
        prevDohEnabled = IptvHttpClient.isDohEnabled()
        prevDohProviderId = IptvHttpClient.currentDohProvider().id
        IptvHttpClient.configureDoh(enabled = false, providerId = prevDohProviderId)
    }

    @After
    fun restoreDnsState() {
        IptvHttpClient.configureDoh(enabled = prevDohEnabled, providerId = prevDohProviderId)
        IptvHttpClient.clearDnsCaches()
    }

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

    @Test
    fun lookupInFlightDuringAFlushIsNotCached() {
        val oldNetwork = InetAddress.getByName("192.168.1.50")
        val newNetwork = InetAddress.getByName("93.184.216.34")
        for (firstLookupFails in listOf(false, true)) {
            var calls = 0
            var onFirstCall: () -> Unit = {}
            val dns = IptvHttpClient.CachedIpv4FirstDns(
                upstreamDns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        calls++
                        if (calls > 1) return listOf(newNetwork)
                        onFirstCall()
                        if (firstLookupFails) throw UnknownHostException(hostname)
                        return listOf(oldNetwork)
                    }
                },
            )
            onFirstCall = {
                dns.clearPositiveCache()
                dns.clearNegativeCache()
            }

            if (firstLookupFails) {
                assertThrows(UnknownHostException::class.java) { dns.lookup("media.example.com") }
            } else {
                assertEquals(listOf(oldNetwork), dns.lookup("media.example.com"))
            }
            assertEquals(listOf(newNetwork), dns.lookup("media.example.com"))
            assertEquals(listOf(newNetwork), dns.lookup("media.example.com"))
            assertEquals("a lookup after the flush is cached as usual", 2, calls)
        }
    }

    private fun failsFromCache(dns: Dns): Boolean =
        assertThrows(UnknownHostException::class.java) { dns.lookup(unresolvableHost) }
            .message.orEmpty().contains("Cached NXDOMAIN")
}
