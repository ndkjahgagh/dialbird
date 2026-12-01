package com.dialbird.app

import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanPinAttemptLimiter
import com.dialbird.app.data.config.LanPinAttemptLimiter.Kind
import com.dialbird.app.data.config.lanPinPeerKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LanPinBruteForceLimiterTest {

    private fun wrong(limiter: LanPinAttemptLimiter, peer: String, now: Long) = limiter.attempt(peer, now) { false }

    @Test
    fun perPeerLockoutStartsAtSixtySecondsAndEscalates() {
        val limiter = LanPinAttemptLimiter()
        var now = 1_000L
        repeat(4) { assertEquals(Kind.INVALID, wrong(limiter, "10.0.0.5", now).kind) }
        val first = wrong(limiter, "10.0.0.5", now)
        assertEquals(Kind.PEER_LOCKED_NOW, first.kind)
        assertEquals(60_000L, first.retryAfterMs)

        var evaluated = false
        val locked = limiter.attempt("10.0.0.5", now + 59_999L) { evaluated = true; true }
        assertEquals(Kind.PEER_LOCKED, locked.kind)
        assertFalse("A locked peer must not get its PIN evaluated", evaluated)

        now += 60_000L
        repeat(4) { assertEquals(Kind.INVALID, wrong(limiter, "10.0.0.5", now).kind) }
        val second = wrong(limiter, "10.0.0.5", now)
        assertEquals(Kind.PEER_LOCKED_NOW, second.kind)
        assertEquals(120_000L, second.retryAfterMs)

        assertEquals(240_000L, limiter.peerLockoutDurationMs(3))
        assertEquals(480_000L, limiter.peerLockoutDurationMs(4))
        assertEquals(600_000L, limiter.peerLockoutDurationMs(5))
        assertEquals(600_000L, limiter.peerLockoutDurationMs(50))
    }

    @Test
    fun unauthenticatedFailuresFromManyPeersNeverStopTheSession() {
        val limiter = LanPinAttemptLimiter()
        var now = 0L
        for (i in 0 until 400) {
            now += 100L
            val outcome = wrong(limiter, "192.168.1.${i % 250}", now)
            assertFalse("Unauthenticated failures must only throttle", outcome.stopSession)
        }
    }

    @Test
    fun globalBudgetThrottlesWithoutEvaluatingThePin() {
        val limiter = LanPinAttemptLimiter(globalBurst = 20, globalRefillIntervalMs = 3_000L)
        val now = 10_000L
        for (i in 1..20) assertEquals(Kind.INVALID, wrong(limiter, "10.1.0.$i", now).kind)
        var evaluated = false
        val throttled = limiter.attempt("10.1.0.99", now) { evaluated = true; true }
        assertEquals(Kind.GLOBAL_THROTTLED, throttled.kind)
        assertFalse("Throttled requests must not act as a PIN oracle", evaluated)
        assertFalse(throttled.stopSession)
        assertTrue(throttled.retryAfterMs in 1L..3_000L)
        // One refill interval later a single guess is allowed again.
        assertEquals(Kind.ACCEPTED, limiter.attempt("10.1.0.99", now + 3_000L) { true }.kind)
    }

    @Test
    fun authenticatedPeerBypassesGlobalThrottleSoAttackersCannotLockOutTheUser() {
        val limiter = LanPinAttemptLimiter(globalBurst = 5, globalRefillIntervalMs = 3_000L)
        val now = 0L
        assertEquals(Kind.ACCEPTED, limiter.attempt("192.168.1.20", now) { true }.kind)
        assertTrue(limiter.hasAuthenticatedPeer)
        for (i in 1..5) wrong(limiter, "192.168.1.${100 + i}", now)
        assertEquals(Kind.GLOBAL_THROTTLED, wrong(limiter, "192.168.1.200", now).kind)
        assertEquals(Kind.ACCEPTED, limiter.attempt("192.168.1.20", now) { true }.kind)
    }

    @Test
    fun spoofedIpRotationCannotExceedTheGlobalGuessBudgetWithinOneSession() {
        val limiter = LanPinAttemptLimiter()
        val sessionMs = 10 * 60_000L
        var evaluatedGuesses = 0
        var now = 0L
        var peer = 0
        // Attacker with unlimited LAN addresses sends a guess every 50 ms from a fresh address.
        while (now <= sessionMs) {
            limiter.attempt("spoof-${peer++}", now) { evaluatedGuesses++; false }
            now += 50L
        }
        // <= burst (20) + 600 s / 3 s (200) = 220 evaluated guesses -> P(success) <= 0.022 % of 10^6.
        assertTrue("evaluated=$evaluatedGuesses", evaluatedGuesses <= 221)
        assertTrue(evaluatedGuesses >= 200)
        assertEquals(evaluatedGuesses, limiter.totalFailures)
    }

    @Test
    fun hardCeilingBurnsPinButOnlyStopsSessionWhenNobodyAuthenticated() {
        val unauthenticated = LanPinAttemptLimiter(globalBurst = 1_000, globalHardCeiling = 10)
        for (i in 1..10) wrong(unauthenticated, "10.2.0.$i", 0L)
        val burned = unauthenticated.attempt("10.2.0.50", 0L) { true }
        assertEquals(Kind.PIN_BURNED, burned.kind)
        assertTrue(burned.stopSession)

        val withUser = LanPinAttemptLimiter(globalBurst = 1_000, globalHardCeiling = 10)
        assertEquals(Kind.ACCEPTED, withUser.attempt("10.3.0.1", 0L) { true }.kind)
        for (i in 2..11) wrong(withUser, "10.3.0.$i", 0L)
        val burnedAfterAuth = withUser.attempt("10.3.0.50", 0L) { true }
        assertEquals(Kind.PIN_BURNED, burnedAfterAuth.kind)
        assertFalse("A session that served an authenticated peer must survive", burnedAfterAuth.stopSession)
        assertEquals(Kind.ACCEPTED, withUser.attempt("10.3.0.1", 0L) { true }.kind)
    }

    @Test
    fun fullPeerTableRefusesNewPeersWithoutEvaluating() {
        val limiter = LanPinAttemptLimiter(globalBurst = 1_000, maxTrackedPeers = 3)
        for (p in 1..3) repeat(5) { wrong(limiter, "peer$p", 0L) }
        var evaluated = false
        val outcome = limiter.attempt("peer4", 0L) { evaluated = true; true }
        assertEquals(Kind.TOO_MANY_PEERS, outcome.kind)
        assertFalse(evaluated)
        // Once lockouts expire, stale peers are evicted and new peers can try again.
        assertEquals(Kind.ACCEPTED, limiter.attempt("peer4", 60_000L) { true }.kind)
    }

    @Test
    fun resetStartsAFreshSession() {
        val limiter = LanPinAttemptLimiter(globalBurst = 1_000)
        repeat(5) { wrong(limiter, "a", 0L) }
        limiter.attempt("b", 0L) { true }
        limiter.reset()
        assertFalse(limiter.hasAuthenticatedPeer)
        assertEquals(0, limiter.totalFailures)
        assertEquals(Kind.INVALID, wrong(limiter, "a", 0L).kind)
    }

    @Test
    fun ipv6PeersOnTheSameSlash64AreDistinctPeers() {
        val user = InetAddress.getByName("2001:db8:1:2::10")
        val attacker = InetAddress.getByName("2001:db8:1:2::66")
        val userKey = lanPinPeerKey(user)
        assertNotEquals("Hosts sharing the LAN /64 must not share lockout/auth state", userKey, lanPinPeerKey(attacker))
        assertEquals(userKey, lanPinPeerKey(InetAddress.getByName("2001:db8:1:2:0:0:0:10")))
        assertEquals("192.168.1.20", lanPinPeerKey(InetAddress.getByName("192.168.1.20")))
        assertEquals("unknown", lanPinPeerKey(null))

        // The attacker's bad PINs can neither lock out nor inherit the authenticated user's state.
        val limiter = LanPinAttemptLimiter()
        assertEquals(Kind.ACCEPTED, limiter.attempt(userKey, 0L) { true }.kind)
        repeat(5) { wrong(limiter, lanPinPeerKey(attacker), 0L) }
        assertEquals(Kind.PEER_LOCKED, wrong(limiter, lanPinPeerKey(attacker), 1L).kind)
        assertEquals(Kind.ACCEPTED, limiter.attempt(userKey, 1L) { true }.kind)
    }

    @Test
    fun onboardingServerNoLongerEndsSessionAfterFifteenFailures() {
        val server = LanOnboardingServer(
            onAddSource = { _, _ -> "ok" },
            onImportBackupJson = { "ok" },
        )
        for (i in 1..16) {
            val res = server.verifyPinResult("192.168.1.${10 + i}", "000000", "en")
            assertFalse(res.ok)
            assertFalse("failure #$i must not stop the session", res.shouldStopSession)
            assertTrue(res.errorCode == "PIN_INVALID" || res.errorCode == "PIN_LOCKED_COOLDOWN")
        }
    }
}
