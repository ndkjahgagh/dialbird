package com.dialbird.app

import com.dialbird.app.DialbirdApplication.NetworkStateFingerprint
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.Proxy
import java.net.UnknownHostException

class PlaybackDnsAndProxyTest {
    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    private val playbackDns get() = MpvStreamSecurity.defaultRedirectProbeClient.dns
    private val wifi = NetworkStateFingerprint(100L, transportMask = 1, hasInternet = true, validated = true)

    // An IP literal resolves without network traffic, yet still goes through the positive cache.
    private val resolvableHost = "93.184.216.34"

    // A label over 63 characters fails in the local resolver without a query.
    private val unresolvableHost = "x".repeat(64) + ".invalid"

    @Before
    fun useSystemDns() = IptvHttpClient.configureDoh(enabled = false)

    @Test
    fun libmpvPreflightRetriesAFailedLookupOnceTheNetworkIsValidated() {
        assertFalse(preflightFailsFromCache())
        assertTrue(preflightFailsFromCache())

        DialbirdApplication.invalidateDnsCaches(wifi.copy(validated = false), wifi)

        assertFalse(preflightFailsFromCache())
    }

    @Test
    fun resolvedAddressesSurviveRevalidationButNotANetworkChange() {
        val first = playbackDns.lookup(resolvableHost)

        DialbirdApplication.invalidateDnsCaches(null, wifi)
        DialbirdApplication.invalidateDnsCaches(wifi, wifi)
        DialbirdApplication.invalidateDnsCaches(wifi.copy(validated = false), wifi)
        assertSame(first, playbackDns.lookup(resolvableHost))

        DialbirdApplication.invalidateDnsCaches(wifi, wifi.copy(networkHandle = 200L))
        val second = playbackDns.lookup(resolvableHost)
        assertNotSame(first, second)

        DialbirdApplication.invalidateDnsCaches(wifi, wifi.copy(transportMask = 2))
        assertNotSame(second, playbackDns.lookup(resolvableHost))
    }

    @Test
    fun libmpvPreflightBypassesTheSystemProxy() {
        assertEquals(Proxy.NO_PROXY, MpvStreamSecurity.defaultRedirectProbeClient.proxy)
    }

    private fun preflightFailsFromCache(): Boolean =
        assertThrows(UnknownHostException::class.java) { playbackDns.lookup(unresolvableHost) }
            .message.orEmpty().contains("Cached NXDOMAIN")
}
