package com.dialbird.app.data.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.IOException

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class LanTvCloneClientBase()

internal expect fun platformDecimalDigitOrNull(ch: Char): Int?

data class DiscoveredCloneTv(
    val hostIp: String,
    val port: Int,
    val fingerprintPrefix: String,
    val deviceLabel: String,
)

@Serializable
internal data class CloneExportResponse(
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
object LanTvCloneClient : LanTvCloneClientBase() {
    const val DISCOVERY_PORT = 49812
    const val DISCOVERY_QUERY = "DIALBIRD_CLONE_DISCOVER_V1"
    const val DISCOVERY_REPLY_PREFIX = "DIALBIRD_CLONE_HERE_V1|"
    const val MIN_FINGERPRINT_HEX_CHARS = 32
    const val FULL_SHA256_HEX_CHARS = 64

    /** Hex length of the visual Security Code from [formatVisualVerificationCode] (80 bits). */
    const val SAS_HEX_CHARS = 20

    /** H01: Minimum leading Security Code characters (64 bits) the user must type from the sharing TV. */
    const val MIN_SAS_ENTRY_CHARS = 16
    private val SAS_SEPARATORS = setOf('-', ':', '.', '·', '‐', '‑', '‒', '–', '—', '−')
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    internal const val MAX_RESPONSE_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES + 512 * 1024
    internal val json = Json { ignoreUnknownKeys = true }

    fun normalizeFingerprintHex(raw: String): String =
        raw.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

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
        // P2-28: Require exact 64-hex (256-bit) SHA-256 fingerprint so 128-bit prefixes never diverge from full certs.
        if (norm.length != FULL_SHA256_HEX_CHARS) return ""
        val digest = PlatformCrypto.sha256("DIALBIRD_SAS_V1:$norm".encodeToByteArray())
        return buildString(20) {
            for (i in 0 until 10) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_UPPER[b ushr 4])
                append(HEX_UPPER[b and 0x0F])
            }
        }.chunked(4).joinToString("-")
    }

    private fun unicodeDecimalDigitOrNull(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in '\u0660'..'\u0669' -> c - '\u0660'
        in '\u06F0'..'\u06F9' -> c - '\u06F0'
        in '\u07C0'..'\u07C9' -> c - '\u07C0'
        in '\u0966'..'\u096F' -> c - '\u0966'
        in '\u09E6'..'\u09EF' -> c - '\u09E6'
        in '\u0A66'..'\u0A6F' -> c - '\u0A66'
        in '\u0AE6'..'\u0AEF' -> c - '\u0AE6'
        in '\u0B66'..'\u0B6F' -> c - '\u0B66'
        in '\u0BE6'..'\u0BEF' -> c - '\u0BE6'
        in '\u0C66'..'\u0C6F' -> c - '\u0C66'
        in '\u0CE6'..'\u0CEF' -> c - '\u0CE6'
        in '\u0D66'..'\u0D6F' -> c - '\u0D66'
        in '\u0E50'..'\u0E59' -> c - '\u0E50'
        in '\u0ED0'..'\u0ED9' -> c - '\u0ED0'
        in '\u0F20'..'\u0F29' -> c - '\u0F20'
        in '\u1040'..'\u1049' -> c - '\u1040'
        in '\u17E0'..'\u17E9' -> c - '\u17E0'
        in '\u1810'..'\u1819' -> c - '\u1810'
        else -> platformDecimalDigitOrNull(c)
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
            val c = if (ch in '！'..'～') Char(ch.code - 0xFEE0) else ch
            if (c.isWhitespace() || c in SAS_SEPARATORS) continue
            val digit = unicodeDecimalDigitOrNull(c)
            if (digit != null) {
                out.append(Char('0'.code + digit))
                continue
            }
            when (val u = c.uppercaseChar()) {
                in 'A'..'F' -> out.append(u)
                'O' -> out.append('0')
                'I', 'L' -> out.append('1')
                else -> return null
            }
        }
        return out.toString()
    }

    /**
     * Compares the Security Code the user TYPED from the sharing TV's screen against the code derived
     * from the certificate the probe actually received. Only [SasEntryResult.MATCH] may lead to pinning
     * [certSha256ColonHex] and releasing the PIN.
     */
    fun checkTypedVerificationCode(certSha256ColonHex: String, typed: String): SasEntryResult {
        val expected = normalizeFingerprintHex(formatVisualVerificationCode(certSha256ColonHex))
        if (expected.length != SAS_HEX_CHARS) return SasEntryResult.MISMATCH
        val entry = normalizeSasEntry(typed) ?: return SasEntryResult.INVALID
        if (entry.length < MIN_SAS_ENTRY_CHARS) return SasEntryResult.TOO_SHORT
        if (entry.length > expected.length) return SasEntryResult.MISMATCH
        val same = PlatformCrypto.constantTimeEquals(
            entry.encodeToByteArray(),
            expected.substring(0, entry.length).encodeToByteArray(),
        )
        return if (same) SasEntryResult.MATCH else SasEntryResult.MISMATCH
    }

    fun isPinReleaseAllowed(pinnedFingerprint: String): Boolean =
        normalizeFingerprintHex(pinnedFingerprint).length >= MIN_FINGERPRINT_HEX_CHARS

    fun formatFingerprintPrefix128(certSha256ColonHex: String): String {
        val norm = normalizeFingerprintHex(certSha256ColonHex)
        if (norm.length < MIN_FINGERPRINT_HEX_CHARS) return norm
        return norm.substring(0, MIN_FINGERPRINT_HEX_CHARS).chunked(4).joinToString(" ")
    }

    fun parseDiscoveryReply(payload: String, senderIp: String): DiscoveredCloneTv? {
        if (!payload.startsWith(DISCOVERY_REPLY_PREFIX)) return null
        val parts = payload.removePrefix(DISCOVERY_REPLY_PREFIX).split('|', limit = 3)
        if (parts.size < 3) return null
        val port = parts[0].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        val label = parts[2].trim().take(48).ifBlank { "Dialbird TV" }
        return DiscoveredCloneTv(
            hostIp = senderIp,
            port = port,
            fingerprintPrefix = "",
            deviceLabel = label,
        )
    }
}
