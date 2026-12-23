package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import kotlinx.serialization.json.Json
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Companion bearer + optional mTLS fingerprint authenticator and bounded IP-based pairing
 * rate limiter for [LanDvrCompanionServer] (`VP2-OPS-06`).
 */
internal class CompanionAuthLimiter(
    private val tlsKeyStore: WindowsTlsKeyStore,
    private val json: Json,
    private val nowMsProvider: () -> Long,
    private val serverFingerprintProvider: () -> String,
    private val maxTrackedIps: Int = MAX_PAIR_TRACKED_IPS,
) {
    private data class PairRateLimitEntry(
        var windowStartMs: Long = 0L,
        var failureCount: Int = 0,
        var lockedUntilMs: Long = 0L,
        var lastAccessMs: Long = 0L,
    )

    private val pairAttemptsByIp = ConcurrentHashMap<String, PairRateLimitEntry>()
    private val mapEvictLock = Any()

    fun pairingSecret(): String = tlsKeyStore.getOrCreateCompanionPairingSecret()

    /** M02: Revokes the paired client identified by its Authorization header and optional mTLS cert fingerprint. */
    fun revokeByAuthorization(headers: Map<String, String>, peerCertFp: String?): Boolean {
        val auth = headers["authorization"].orEmpty()
        if (!auth.startsWith("Bearer ", ignoreCase = true)) return false
        val token = auth.substring(7).trim()
        if (token.isEmpty()) return false
        return tlsKeyStore.removePairedClientByToken(token, peerCertFp)
    }

    fun trackedIpCount(): Int = pairAttemptsByIp.size

    fun isAuthorized(headers: Map<String, String>, peerCertFp: String?): Boolean {
        val auth = headers["authorization"].orEmpty()
        if (!auth.startsWith("Bearer ", ignoreCase = true)) return false
        val token = auth.substring(7).trim()
        if (token.isEmpty()) return false
        val clients = tlsKeyStore.listPairedClients()
        if (clients.isEmpty()) return false
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val normalizedPeerFp = peerCertFp?.let(::normalizeHexFingerprint)

        var authorized = false
        for (client in clients) {
            val tokenMatches = MessageDigest.isEqual(
                client.bearerToken.toByteArray(Charsets.UTF_8),
                tokenBytes,
            )
            if (!tokenMatches) continue
            val boundCert = client.certSha256Fingerprint?.trim()?.takeIf { it.isNotEmpty() }
            if (boundCert != null) {
                val expectedFp = normalizeHexFingerprint(boundCert)
                if (normalizedPeerFp != null &&
                    MessageDigest.isEqual(
                        expectedFp.toByteArray(Charsets.US_ASCII),
                        normalizedPeerFp.toByteArray(Charsets.US_ASCII),
                    )
                ) {
                    authorized = true
                }
            } else {
                // Apple URLSession clients pair without a client certificate and rely on pinned server TLS + Bearer.
                authorized = true
            }
        }
        return authorized
    }

    fun handlePair(
        req: CompanionHttpRequest,
        remoteIp: String,
        peerCertFingerprint: String?,
        output: OutputStream,
    ) {
        val now = nowMsProvider()
        val retryAfterSec = checkPairRateLimitRemainingSec(remoteIp, now)
        if (retryAfterSec > 0L) {
            CompanionHttpCodec.writeJsonResponse(
                output = output,
                code = 429,
                jsonBody = json.encodeToString(
                    CompanionErrorDto.serializer(),
                    CompanionErrorDto(error = "Too many pairing attempts"),
                ),
                extraHeaders = "Retry-After: $retryAfterSec\r\n",
            )
            return
        }

        val parsed = runCatching {
            if (req.body.isNotEmpty()) {
                json.decodeFromString(CompanionPairRequest.serializer(), req.body.toString(Charsets.UTF_8))
            } else {
                CompanionPairRequest()
            }
        }.getOrElse {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid pair payload")
            return
        }
        val supplied = req.headers["x-dialbird-pair-secret"]?.takeIf { it.isNotBlank() } ?: parsed.pairSecret
        val expected = pairingSecret()
        if (supplied.isBlank() ||
            !MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        ) {
            recordPairFailure(remoteIp, now)
            CompanionHttpCodec.writeErrorJson(json, output, 403, "Invalid pairing secret")
            return
        }

        val tokenBytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val bearer = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val client = PairedCompanionClient(
            clientId = UUID.randomUUID().toString(),
            label = parsed.label.ifBlank { "Companion" }.take(64),
            certSha256Fingerprint = peerCertFingerprint,
            bearerToken = bearer,
            createdAtMs = now,
        )
        // The secret can be rotated from the desktop app between the check above and this write.
        if (!tlsKeyStore.upsertPairedClient(client, requiredPairingSecret = expected)) {
            recordPairFailure(remoteIp, now)
            CompanionHttpCodec.writeErrorJson(json, output, 403, "Invalid pairing secret")
            return
        }
        clearPairFailures(remoteIp)
        val resp = CompanionPairResponse(
            ok = true,
            clientId = client.clientId,
            bearerToken = bearer,
            serverFingerprint = serverFingerprintProvider(),
        )
        CompanionHttpCodec.writeJsonResponse(
            output,
            200,
            json.encodeToString(CompanionPairResponse.serializer(), resp),
        )
    }

    internal fun checkPairRateLimitRemainingSec(remoteIp: String, nowMs: Long): Long {
        val entry = pairAttemptsByIp[remoteIp] ?: return 0L
        synchronized(entry) {
            entry.lastAccessMs = nowMs
            if (entry.lockedUntilMs > nowMs) {
                return ((entry.lockedUntilMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
            }
            if (entry.lockedUntilMs > 0L && entry.lockedUntilMs <= nowMs) {
                entry.lockedUntilMs = 0L
                entry.failureCount = 0
                entry.windowStartMs = nowMs
            }
            return 0L
        }
    }

    internal fun recordPairFailure(remoteIp: String, nowMs: Long) {
        if (pairAttemptsByIp.size >= maxTrackedIps && !pairAttemptsByIp.containsKey(remoteIp)) {
            pruneTrackedIps(nowMs)
        }
        val entry = pairAttemptsByIp.computeIfAbsent(remoteIp) {
            PairRateLimitEntry(windowStartMs = nowMs, lastAccessMs = nowMs)
        }
        synchronized(entry) {
            entry.lastAccessMs = nowMs
            if (nowMs - entry.windowStartMs > PAIR_WINDOW_MS) {
                entry.windowStartMs = nowMs
                entry.failureCount = 0
            }
            entry.failureCount++
            if (entry.failureCount >= MAX_PAIR_FAILURES) {
                entry.lockedUntilMs = nowMs + PAIR_LOCKOUT_MS
            }
        }
        if (pairAttemptsByIp.size > maxTrackedIps) {
            pruneTrackedIps(nowMs)
        }
    }

    private fun pruneTrackedIps(nowMs: Long) {
        synchronized(mapEvictLock) {
            // First drop expired entries that are neither actively locked nor within their failure window.
            pairAttemptsByIp.entries.removeIf { (_, v) ->
                synchronized(v) { v.lockedUntilMs <= nowMs && nowMs - v.windowStartMs > PAIR_WINDOW_MS }
            }
            if (pairAttemptsByIp.size < maxTrackedIps) return
            // Hard bound (`VP2-OPS-06`): evict oldest entries (preferring unlocked ones first) so
            // spoofed/distributed LAN IPs cannot grow memory unboundedly within the 300s lockout window.
            val targetSize = (maxTrackedIps - 1).coerceAtLeast(0)
            val excess = pairAttemptsByIp.size - targetSize
            if (excess <= 0) return
            val candidates = pairAttemptsByIp.entries.map { (ip, entry) ->
                synchronized(entry) {
                    Triple(ip, entry.lockedUntilMs > nowMs, entry.lastAccessMs)
                }
            }.sortedWith(compareBy<Triple<String, Boolean, Long>> { it.second }.thenBy { it.third })
            for ((ip, _, _) in candidates.take(excess)) {
                pairAttemptsByIp.remove(ip)
            }
        }
    }

    internal fun clearPairFailures(remoteIp: String) {
        pairAttemptsByIp.remove(remoteIp)
    }

    companion object {
        const val MAX_PAIR_FAILURES = 5
        const val PAIR_WINDOW_MS = 60_000L
        const val PAIR_LOCKOUT_MS = 300_000L
        const val MAX_PAIR_TRACKED_IPS = 1024

        fun normalizeHexFingerprint(raw: String): String =
            raw.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
    }
}
