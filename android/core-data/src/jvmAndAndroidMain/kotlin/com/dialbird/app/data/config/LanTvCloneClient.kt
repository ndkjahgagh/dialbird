package com.dialbird.app.data.config

import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

data class DiscoveredCloneTv(
    val hostIp: String,
    val port: Int,
    val fingerprintPrefix: String,
    val deviceLabel: String,
)

@Serializable
private data class CloneExportResponse(
    val ok: Boolean = false,
    val backupJson: String = "",
    val error: String = "",
)

enum class CloneClientErrorCode {
    INVALID_HOST,
    INVALID_PORT,
    INVALID_PIN,
    INVALID_FINGERPRINT,
    FINGERPRINT_MISMATCH,
    RESPONSE_TOO_LARGE,
    EMPTY_RESPONSE,
    SERVER_REJECTED,
    NETWORK_ERROR,
}

/** Outcome of comparing a typed Security Code against the probed certificate's code. */
enum class SasEntryResult {
    TOO_SHORT,
    INVALID,
    MISMATCH,
    MATCH,
}

class CloneClientException(
    val code: CloneClientErrorCode,
    val httpStatus: Int = 0,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * LAN-only TV-to-TV Quick Clone ("Easy Setup") client.
 * Discovers sharing Dialbird TVs via local UDP broadcast (host/port/label hint only) and
 * fetches the configuration snapshot over TLS with strict >=128-bit X.509 SHA-256 fingerprint
 * pinning entered from the sharing TV's screen plus 6-digit PIN authentication.
 */
object LanTvCloneClient {
    const val DISCOVERY_PORT = 49812
    const val DISCOVERY_QUERY = "DIALBIRD_CLONE_DISCOVER_V1"
    const val DISCOVERY_REPLY_PREFIX = "DIALBIRD_CLONE_HERE_V1|"
    const val MIN_FINGERPRINT_HEX_CHARS = 32

    /** Hex length of the visual Security Code from [formatVisualVerificationCode] (80 bits). */
    const val SAS_HEX_CHARS = 20

    /** Minimum leading Security Code characters (32 bits) the user must type from the sharing TV. */
    const val MIN_SAS_ENTRY_CHARS = 8
    private val SAS_SEPARATORS = setOf('-', ':', '.', '·', '‐', '‑', '‒', '–', '—', '−')
    private const val MAX_RESPONSE_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES + 512 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeFingerprintHex(raw: String): String =
        raw.uppercase(Locale.US).filter { it in '0'..'9' || it in 'A'..'F' }

    fun fingerprintMatchesPrefix(certSha256ColonHex: String, expectedPrefix: String): Boolean {
        val full = normalizeFingerprintHex(certSha256ColonHex)
        val prefix = normalizeFingerprintHex(expectedPrefix)
        return prefix.length >= MIN_FINGERPRINT_HEX_CHARS && full.startsWith(prefix)
    }

    /**
     * Compact 80-bit (20-hex) visual Short Authentication String (SAS) derived from the SHA-256
     * of the normalized TLS certificate fingerprint (formatted as `XXXX-XXXX-XXXX-XXXX-XXXX`) so
     * both TVs display the same hard-to-forge confirmation code alongside the 128-bit fingerprint.
     */
    fun formatVisualVerificationCode(certSha256ColonHex: String): String {
        val norm = normalizeFingerprintHex(certSha256ColonHex)
        if (norm.length < MIN_FINGERPRINT_HEX_CHARS) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("DIALBIRD_SAS_V1:$norm".toByteArray(Charsets.US_ASCII))
        return digest.copyOf(10)
            .joinToString("") { String.format(Locale.US, "%02X", it) }
            .chunked(4)
            .joinToString("-")
    }

    /**
     * Normalizes a Security Code typed on the receiving TV: drops whitespace and dash/colon
     * separators, uppercases, maps any Unicode decimal digit (Arabic-Indic, Devanagari, full-width)
     * to ASCII, folds full-width Latin letters, and maps the look-alikes O→0 and I/L→1 (none of which
     * are hex letters, so the mapping is unambiguous). Returns null if any other character remains.
     */
    fun normalizeSasEntry(raw: String): String? {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            val c = if (ch in '！'..'～') (ch.code - 0xFEE0).toChar() else ch
            when {
                c.isWhitespace() || c in SAS_SEPARATORS -> Unit
                Character.isDigit(c) -> {
                    val d = Character.digit(c, 10)
                    if (d < 0) return null
                    out.append('0' + d)
                }
                else -> when (val u = c.uppercaseChar()) {
                    in 'A'..'F' -> out.append(u)
                    'O' -> out.append('0')
                    'I', 'L' -> out.append('1')
                    else -> return null
                }
            }
        }
        return out.toString()
    }

    /**
     * Compares the Security Code the user TYPED from the sharing TV's screen against the code derived
     * from the certificate the probe actually received. Only [SasEntryResult.MATCH] may lead to pinning
     * [certSha256ColonHex] and releasing the PIN. The receiving TV must never display the derived code,
     * otherwise a LAN impostor's code could simply be copied back.
     */
    fun checkTypedVerificationCode(certSha256ColonHex: String, typed: String): SasEntryResult {
        val expected = normalizeFingerprintHex(formatVisualVerificationCode(certSha256ColonHex))
        if (expected.length != SAS_HEX_CHARS) return SasEntryResult.MISMATCH
        val entry = normalizeSasEntry(typed) ?: return SasEntryResult.INVALID
        if (entry.length < MIN_SAS_ENTRY_CHARS) return SasEntryResult.TOO_SHORT
        if (entry.length > expected.length) return SasEntryResult.MISMATCH
        val same = MessageDigest.isEqual(
            entry.toByteArray(Charsets.US_ASCII),
            expected.substring(0, entry.length).toByteArray(Charsets.US_ASCII),
        )
        return if (same) SasEntryResult.MATCH else SasEntryResult.MISMATCH
    }

    /**
     * The PIN may only be sent once a fingerprint of at least [MIN_FINGERPRINT_HEX_CHARS] hex chars is
     * pinned, i.e. after a typed Security Code matched or the user transcribed the fingerprint manually.
     */
    fun isPinReleaseAllowed(pinnedFingerprint: String): Boolean =
        normalizeFingerprintHex(pinnedFingerprint).length >= MIN_FINGERPRINT_HEX_CHARS

    /** Formats the first 32 hex chars (128 bits) of a SHA-256 fingerprint into readable 4-char groups. */
    fun formatFingerprintPrefix128(certSha256ColonHex: String): String {
        val norm = normalizeFingerprintHex(certSha256ColonHex)
        if (norm.length < MIN_FINGERPRINT_HEX_CHARS) return norm
        return norm.substring(0, MIN_FINGERPRINT_HEX_CHARS).chunked(4).joinToString(" ")
    }

    /**
     * Probes the peer LAN TLS server's leaf X.509 certificate over a direct TLS handshake WITHOUT
     * sending any HTTP request or PIN, returning the full colon-separated SHA-256 fingerprint so
     * the receiving TV can display the visual SAS code + 128-bit fingerprint for one-click visual
     * comparison against the sharing TV's screen (UI-P1-14).
     */
    fun probeServerCertificateFingerprint(host: String, port: Int): String {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_HOST,
                message = "Clone host must be a private LAN IP address or local hostname.",
            )
        }
        val verifiedLanAddresses = runCatching {
            val hostOnly = cleanHost.removePrefix("[").removeSuffix("]")
            InetAddress.getAllByName(hostOnly).toList()
        }.getOrNull()?.takeIf { list ->
            list.isNotEmpty() && list.all { SmbRecordingStorage.isAllowedLanInetAddress(it) }
        } ?: throw CloneClientException(
            CloneClientErrorCode.INVALID_HOST,
            message = "Clone host did not resolve exclusively to a private LAN address.",
        )
        if (port !in 1024..65535) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PORT, message = "Invalid port number.")
        }
        var capturedSha256: String? = null
        val probeTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client auth not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing peer TLS certificate")
                leaf.checkValidity()
                leaf.verify(leaf.publicKey)
                capturedSha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(probeTrustManager), SecureRandom())
        }
        try {
            val rawSock = java.net.Socket()
            rawSock.connect(java.net.InetSocketAddress(verifiedLanAddresses.first(), port), 6_000)
            rawSock.soTimeout = 6_000
            (sslCtx.socketFactory.createSocket(rawSock, cleanHost, port, true) as javax.net.ssl.SSLSocket).use { tlsSock ->
                tlsSock.startHandshake()
            }
        } catch (ssl: javax.net.ssl.SSLHandshakeException) {
            throw CloneClientException(
                CloneClientErrorCode.FINGERPRINT_MISMATCH,
                message = "TLS certificate inspection failed",
                cause = ssl,
            )
        } catch (io: IOException) {
            throw CloneClientException(
                CloneClientErrorCode.NETWORK_ERROR,
                message = io.message ?: "Could not connect to source TV",
                cause = io,
            )
        }
        return capturedSha256 ?: throw CloneClientException(
            CloneClientErrorCode.FINGERPRINT_MISMATCH,
            message = "Peer did not present a TLS certificate",
        )
    }

    fun parseDiscoveryReply(payload: String, senderIp: String): DiscoveredCloneTv? {
        if (!payload.startsWith(DISCOVERY_REPLY_PREFIX)) return null
        val parts = payload.removePrefix(DISCOVERY_REPLY_PREFIX).split('|', limit = 3)
        if (parts.size < 3) return null
        val port = parts[0].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        // Never trust an unauthenticated UDP fingerprint for TLS pinning; callers must require
        // manual visual verification of >=32 hex chars shown on the sharing TV's screen.
        val label = parts[2].trim().take(48).ifBlank { "Dialbird TV" }
        return DiscoveredCloneTv(
            hostIp = senderIp,
            port = port,
            fingerprintPrefix = "",
            deviceLabel = label,
        )
    }

    fun discoverSharingTvs(timeoutMs: Long = 1_500L): List<DiscoveredCloneTv> {
        val found = LinkedHashMap<String, DiscoveredCloneTv>()
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return emptyList()
        socket.use { sock ->
            runCatching { sock.broadcast = true }
            sock.soTimeout = 350
            val queryBytes = DISCOVERY_QUERY.toByteArray(Charsets.US_ASCII)
            val targets = LinkedHashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) targets.add(bcast)
                    }
                }
            }
            for (dest in targets) {
                runCatching {
                    sock.send(DatagramPacket(queryBytes, queryBytes.size, dest, DISCOVERY_PORT))
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 4_000L)
            val recvBuf = ByteArray(512)
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val addr = pkt.address ?: continue
                if (!SmbRecordingStorage.isAllowedLanInetAddress(addr)) continue
                val ip = addr.hostAddress ?: continue
                val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                val parsed = parseDiscoveryReply(text, ip) ?: continue
                found["$ip:${parsed.port}"] = parsed
            }
        }
        return found.values.toList()
    }

    fun pullBackupJson(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_HOST,
                message = "Clone host must be a private LAN IP address or local hostname.",
            )
        }
        val verifiedLanAddresses = runCatching {
            val hostOnly = cleanHost.removePrefix("[").removeSuffix("]")
            InetAddress.getAllByName(hostOnly).toList()
        }.getOrNull()?.takeIf { list ->
            list.isNotEmpty() && list.all { SmbRecordingStorage.isAllowedLanInetAddress(it) }
        } ?: throw CloneClientException(
            CloneClientErrorCode.INVALID_HOST,
            message = "Clone host did not resolve exclusively to a private LAN address.",
        )
        if (port !in 1024..65535) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PORT, message = "Invalid port number.")
        }
        val cleanPin = pin.trim()
        if (cleanPin.length != 6 || !cleanPin.all(Char::isDigit)) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PIN, message = "Enter the 6-digit PIN shown on the other TV.")
        }
        val normPrefix = normalizeFingerprintHex(expectedFingerprintPrefix)
        if (normPrefix.length < MIN_FINGERPRINT_HEX_CHARS) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_FINGERPRINT,
                message = "Enter at least $MIN_FINGERPRINT_HEX_CHARS hex characters of the TLS fingerprint shown on the other TV.",
            )
        }

        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client auth not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing peer TLS certificate")
                leaf.checkValidity()
                leaf.verify(leaf.publicKey)
                val sha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
                if (!fingerprintMatchesPrefix(sha256, normPrefix)) {
                    throw CertificateException("TLS fingerprint mismatch — check the fingerprint shown on the other TV.")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
        }
        val pinnedDns = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> = verifiedLanAddresses
        }
        val client = OkHttpClient.Builder()
            .dns(pinnedDns)
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true } // Verified strictly via >=128-bit leaf certificate SHA-256 pinning above
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val formattedHost = if (':' in cleanHost && !cleanHost.startsWith("[")) "[$cleanHost]" else cleanHost
        val origin = "https://$formattedHost:$port"
        val req = Request.Builder()
            .url("$origin/api/clone-export")
            .header("Origin", origin)
            .header("X-Setup-Pin", cleanPin)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        try {
            val resp = try {
                client.newCall(req).execute()
            } catch (ssl: javax.net.ssl.SSLHandshakeException) {
                throw CloneClientException(
                    CloneClientErrorCode.FINGERPRINT_MISMATCH,
                    message = "TLS fingerprint verification failed",
                    cause = ssl,
                )
            } catch (io: IOException) {
                throw CloneClientException(
                    CloneClientErrorCode.NETWORK_ERROR,
                    message = io.message ?: "Could not connect to source TV",
                    cause = io,
                )
            }
            resp.use { r ->
                val bodyBytes = r.body?.source()?.use { src ->
                    if (src.request(MAX_RESPONSE_BYTES.toLong() + 1L)) {
                        throw CloneClientException(CloneClientErrorCode.RESPONSE_TOO_LARGE, message = "Backup response exceeded 2 MiB limit")
                    }
                    src.readByteArray()
                } ?: throw CloneClientException(CloneClientErrorCode.EMPTY_RESPONSE, message = "Empty response from source TV")
                val bodyText = String(bodyBytes, Charsets.UTF_8)
                val parsed = runCatching { json.decodeFromString<CloneExportResponse>(bodyText) }.getOrNull()
                if (!r.isSuccessful || parsed == null || !parsed.ok || parsed.backupJson.isBlank()) {
                    val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: "TV clone failed (HTTP ${r.code})"
                    throw CloneClientException(CloneClientErrorCode.SERVER_REJECTED, httpStatus = r.code, message = msg)
                }
                return parsed.backupJson
            }
        } finally {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }
}
