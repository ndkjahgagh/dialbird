package com.dialbird.app.data.config

import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/**
 * Per-peer key for [LanPinAttemptLimiter]: the FULL remote address (IPv6 scope id dropped).
 *
 * IPv6 used to be keyed by its /64 prefix, but every SLAAC host on a home LAN shares that /64, so
 * any IPv6 LAN host (a) shared the user's per-peer lockout and could lock the user's phone/PC out
 * with 5 bad PINs, and (b) inherited the user's "authenticated" status and bypassed the global
 * guess budget. Address rotation no longer buys extra guesses because unauthenticated guesses are
 * capped by the limiter's global budget regardless of how many peer keys exist.
 */
fun lanPinPeerKey(remote: InetAddress?): String = when (remote) {
    null -> "unknown"
    is Inet6Address -> remote.address.joinToString("") { String.format(Locale.US, "%02x", it) }
    else -> remote.hostAddress ?: "unknown"
}

/**
 * Pure (clock-injected, not thread-safe: callers synchronize) brute-force limiter for the 6-digit
 * LAN onboarding PIN.
 *
 * Layers:
 *  1. Per-peer lockout with escalating backoff: every [perPeerMaxFailures] wrong PINs lock that
 *     peer for 60 s, then 120 s, 240 s, 480 s, capped at [maxPeerLockoutMs] (10 min).
 *  2. Global token bucket shared by all NOT-yet-authenticated peers: [globalBurst] tokens, one
 *     token refilled every [globalRefillIntervalMs]. Each wrong PIN costs one token. With no token
 *     left the request is throttled (429) WITHOUT evaluating the PIN, so throttled requests give
 *     an attacker no oracle and rotating spoofed IPs does not raise the guess rate. Correct PINs
 *     cost nothing. Peers that already authenticated this session bypass the global bucket (they
 *     stay subject to their own per-peer lockout) so an attacker draining the bucket cannot lock
 *     out the user's own phone/PC.
 *  3. Hard ceiling of [globalHardCeiling] total wrong PINs per session (backstop): afterwards the
 *     PIN is treated as burned for unauthenticated peers. The session is only stopped when no
 *     peer has authenticated yet; unauthenticated failures never end a session that has already
 *     served an authenticated peer.
 */
class LanPinAttemptLimiter(
    private val perPeerMaxFailures: Int = 5,
    private val basePeerLockoutMs: Long = 60_000L,
    private val maxPeerLockoutMs: Long = 10 * 60_000L,
    private val globalBurst: Int = 20,
    private val globalRefillIntervalMs: Long = 3_000L,
    private val globalHardCeiling: Int = 1_000,
    private val maxTrackedPeers: Int = 1_024,
) {
    enum class Kind {
        /** PIN matched; the peer is now authenticated for this session. */
        ACCEPTED,
        /** Wrong PIN, no lockout yet. */
        INVALID,
        /** Wrong PIN that just triggered this peer's lockout. */
        PEER_LOCKED_NOW,
        /** Peer is in its lockout window; PIN not evaluated. */
        PEER_LOCKED,
        /** Global failure budget exhausted; PIN not evaluated. Throttle only, never stops the session. */
        GLOBAL_THROTTLED,
        /** Peer table is full of locked/tracked peers; PIN not evaluated. */
        TOO_MANY_PEERS,
        /** Session-wide hard ceiling of wrong PINs reached; PIN not evaluated for unauthenticated peers. */
        PIN_BURNED,
    }

    data class Outcome(val kind: Kind, val stopSession: Boolean = false, val retryAfterMs: Long = 0L)

    // Long.MIN_VALUE sentinel ensures negative monotonic clocks never misclassify an unlocked peer as locked.
    private class PeerState(
        var failedAttempts: Int = 0,
        var lockoutUntilMs: Long = Long.MIN_VALUE,
        var lockoutCount: Int = 0,
    )

    private val peers = HashMap<String, PeerState>()
    private val authenticatedPeers = HashSet<String>()
    private var tokens: Double = globalBurst.toDouble()
    private var lastRefillMs: Long = Long.MIN_VALUE
    var totalFailures: Int = 0
        private set

    val hasAuthenticatedPeer: Boolean get() = authenticatedPeers.isNotEmpty()

    fun reset() {
        peers.clear()
        authenticatedPeers.clear()
        tokens = globalBurst.toDouble()
        lastRefillMs = Long.MIN_VALUE
        totalFailures = 0
    }

    /**
     * Decides whether [peerKey] may have its PIN checked at [nowMs] (monotonic ms) and records the
     * result. [pinMatches] is only invoked when the attempt is allowed to be evaluated.
     */
    fun attempt(peerKey: String, nowMs: Long, pinMatches: () -> Boolean): Outcome {
        refill(nowMs)
        val authenticated = peerKey in authenticatedPeers
        val existing = peers[peerKey]
        if (existing != null && existing.lockoutUntilMs != Long.MIN_VALUE && nowMs < existing.lockoutUntilMs) {
            return Outcome(Kind.PEER_LOCKED, retryAfterMs = existing.lockoutUntilMs - nowMs)
        }
        if (!authenticated) {
            if (totalFailures >= globalHardCeiling) {
                return Outcome(Kind.PIN_BURNED, stopSession = !hasAuthenticatedPeer)
            }
            if (tokens < 1.0) {
                val wait = ((1.0 - tokens) * globalRefillIntervalMs).toLong().coerceAtLeast(1L)
                return Outcome(Kind.GLOBAL_THROTTLED, retryAfterMs = wait)
            }
            if (existing == null && peers.size >= maxTrackedPeers) {
                peers.entries.removeIf { (key, s) ->
                    key !in authenticatedPeers && s.lockoutUntilMs <= nowMs && s.failedAttempts == 0 && s.lockoutCount == 0
                }
                if (peers.size >= maxTrackedPeers) {
                    peers.entries.removeIf { (key, s) -> key !in authenticatedPeers && s.lockoutUntilMs <= nowMs }
                }
                if (peers.size >= maxTrackedPeers) return Outcome(Kind.TOO_MANY_PEERS)
            }
        }
        if (pinMatches()) {
            authenticatedPeers += peerKey
            peers[peerKey]?.failedAttempts = 0
            return Outcome(Kind.ACCEPTED)
        }
        totalFailures++
        if (!authenticated) tokens -= 1.0
        val state = existing ?: PeerState().also { peers[peerKey] = it }
        state.failedAttempts++
        if (state.failedAttempts >= perPeerMaxFailures) {
            state.failedAttempts = 0
            state.lockoutCount++
            val duration = peerLockoutDurationMs(state.lockoutCount)
            state.lockoutUntilMs = nowMs + duration
            return Outcome(Kind.PEER_LOCKED_NOW, retryAfterMs = duration)
        }
        return Outcome(Kind.INVALID)
    }

    /** Escalating per-peer lockout: base * 2^(n-1), capped. [lockoutNumber] is 1-based. */
    fun peerLockoutDurationMs(lockoutNumber: Int): Long {
        val shift = (lockoutNumber - 1).coerceIn(0, 20)
        return (basePeerLockoutMs shl shift).coerceAtMost(maxPeerLockoutMs)
    }

    private fun refill(nowMs: Long) {
        if (lastRefillMs == Long.MIN_VALUE) {
            lastRefillMs = nowMs
            return
        }
        val elapsed = nowMs - lastRefillMs
        if (elapsed <= 0L) return
        tokens = (tokens + elapsed.toDouble() / globalRefillIntervalMs).coerceAtMost(globalBurst.toDouble())
        lastRefillMs = nowMs
    }
}
