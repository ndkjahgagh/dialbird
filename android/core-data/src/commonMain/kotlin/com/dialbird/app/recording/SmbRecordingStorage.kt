package com.dialbird.app.recording

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.platformNormalizeNfkd
import kotlin.time.Clock
import okio.IOException

class StorageSinkException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

open class SmbEncryptionRequiredException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

sealed class SmbDeleteResult {
    data object Deleted : SmbDeleteResult()
    data object NotFound : SmbDeleteResult()
    data class Failed(val reason: String) : SmbDeleteResult()
}

sealed class SmbSizeResult {
    data class Found(val bytes: Long) : SmbSizeResult()
    data object NotFound : SmbSizeResult()
    data object Unreachable : SmbSizeResult()
}

sealed class SmbTextReadResult {
    data class Found(val text: String) : SmbTextReadResult()
    data object NotFound : SmbTextReadResult()
    data object ReadError : SmbTextReadResult()
}

data class SmbTestResult(
    val ok: Boolean,
    val encrypted: Boolean = false,
    val detail: String = "",
    val errorCode: String? = null,
)

/**
 * Active exclusive-lock session handle exposed by [SmbRecordingStorage.withExclusiveIndexLockSession]
 * so household index read-modify-write executes atomically within one server-side SMB lock hold.
 */
interface SmbIndexSession {
    fun readTextFileResult(cleanPath: String, maxBytes: Int = 2 * 1024 * 1024): SmbTextReadResult
    fun writeTextFileAtomic(cleanPath: String, content: String): Boolean
}

interface SmbPlatformTransport {
    fun testConnection(config: SmbDvrConfig): SmbTestResult
    fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult
    fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult
    fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult
    fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean
    fun withExclusiveIndexLockSession(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int,
        block: (SmbIndexSession) -> Boolean,
    ): Boolean
    fun <T> withProcessShareLock(
        lockKey: String,
        fallback: (() -> T) -> T,
        block: () -> T,
    ): T = fallback(block)
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class SmbRecordingStorageBase()

internal expect fun defaultSmbPlatformTransport(): SmbPlatformTransport

internal expect fun platformResolveSmbHostBytes(host: String): List<ByteArray>?

object SmbRecordingStorage : SmbRecordingStorageBase() {
    const val SMB_URI_SCHEME = "smb"
    const val SMB_URI_AUTHORITY = "dialbird-nas"
    const val DEFAULT_SMB_PORT = 445

    private val HOSTNAME_RE = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")
    private val FORBIDDEN_PATH_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
    internal val BLOCKED_HOSTNAMES = setOf(
        "localhost",
        "localhost.localdomain",
        "metadata",
        "metadata.google.internal",
        "169.254.169.254",
        "100.100.100.200",
    )
    private val WIN32_RESERVED_DEVICE_RE = Regex("""^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$""", RegexOption.IGNORE_CASE)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val DISALLOWED_FILENAME_CHAR_RE = Regex("""[^A-Za-z0-9._\- ()]+""")
    private val MULTI_UNDERSCORE_RE = Regex("""_+""")

    private val defaultTransport: SmbPlatformTransport by lazy { defaultSmbPlatformTransport() }
    @kotlin.concurrent.Volatile
    internal var testTransportOverride: SmbPlatformTransport? = null
    private val transport: SmbPlatformTransport
        get() = testTransportOverride ?: defaultTransport

    /**
     * Computes a deterministic identifier for an SMB server+share target regardless of whether
     * [SmbDvrConfig.enabled] is currently true, so existing recording rows stay isolated to the
     * NAS share they were written to.
     */
    fun computeTargetId(config: SmbDvrConfig): String? {
        val parsed = parseHostAndPort(config.host) ?: return null
        val cleanShare = sanitizeShareName(config.share) ?: return null
        val canonicalHost = if (':' in parsed.host) {
            DialbirdIpUtils.parseIpv6Literal(parsed.host)?.let(::formatJavaCanonicalIpv6) ?: parsed.host
        } else {
            parsed.host
        }
        val canonical = "$canonicalHost:${parsed.port}/${cleanShare.lowercase()}"
        val digest = PlatformCrypto.sha256(canonical.encodeToByteArray())
        return buildString(32) {
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private fun formatJavaCanonicalIpv6(bytes: ByteArray): String {
        if (bytes.size != 16) return ""
        val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
        if (isV4Mapped) {
            return "${bytes[12].toInt() and 0xFF}.${bytes[13].toInt() and 0xFF}.${bytes[14].toInt() and 0xFF}.${bytes[15].toInt() and 0xFF}"
        }
        return buildString(39) {
            for (i in 0 until 8) {
                if (i > 0) append(':')
                val hextet = ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
                append(hextet.toString(16))
            }
        }
    }

    internal fun <T> withProcessShareLock(
        lockKey: String,
        fallback: (() -> T) -> T,
        block: () -> T,
    ): T = transport.withProcessShareLock(lockKey, fallback, block)

    data class ParsedHostPort(
        val host: String,
        val port: Int,
    )

    fun parseHostAndPort(rawHost: String): ParsedHostPort? =
        LanHostAddressPolicy.parseHostAndPort(rawHost, DEFAULT_SMB_PORT)
            ?.let { (host, port) -> ParsedHostPort(host, port) }

    /**
     * Strict LAN/Private-IP address guard: permits RFC1918 (10/8, 172.16/12, 192.168/16),
     * RFC6598 (100.64/10), non-metadata link-local (169.254/16, fe80::/10), and IPv6 ULA (fc00::/7).
     * Refuses public WAN IPs, loopback, unspecified, multicast, and cloud metadata endpoints.
     */
    fun isAllowedLanAddressBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 16 && (0..9).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0.toByte() && bytes[11] == 0.toByte() &&
            !(0..14).all { bytes[it] == 0.toByte() }
        ) {
            return DialbirdIpUtils.isAllowedLanAddressBytes(byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15]))
        }
        return DialbirdIpUtils.isAllowedLanAddressBytes(bytes)
    }

    internal fun isAllowedLanSmbHostWithResolver(
        host: String,
        resolver: (String) -> List<ByteArray>?,
    ): Boolean {
        val parsed = parseHostAndPort(host) ?: return false
        val normalized = parsed.host
        if (normalized in BLOCKED_HOSTNAMES) return false

        DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            return isAllowedLanAddressBytes(bytes)
        }

        if (':' in normalized) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(normalized) ?: return false
            return isAllowedLanAddressBytes(bytes)
        }

        if (!HOSTNAME_RE.matches(normalized)) return false

        val resolved = resolver(normalized)
        if (resolved != null && resolved.isNotEmpty()) {
            return resolved.all { isAllowedLanAddressBytes(it) }
        }
        return LanHostAddressPolicy.isAllowedLanHostString(normalized)
    }

    internal sealed class PinnedLanHostResult {
        data class Pinned(val hostAndPort: String) : PinnedLanHostResult()
        data object NonLanHost : PinnedLanHostResult()
        data object Unresolved : PinnedLanHostResult()
    }

    private fun formatPinnedIpHostAndPort(bytes: ByteArray, port: Int): String? {
        val ipLiteral = when (bytes.size) {
            4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
            16 -> formatJavaCanonicalIpv6(bytes).takeIf { it.isNotEmpty() } ?: return null
            else -> return null
        }
        return if (port == DEFAULT_SMB_PORT) {
            ipLiteral
        } else if (':' in ipLiteral) {
            "[$ipLiteral]:$port"
        } else {
            "$ipLiteral:$port"
        }
    }

    internal fun resolveAndPinLanHostWithResolver(
        rawHost: String,
        resolver: (String) -> List<ByteArray>?,
    ): PinnedLanHostResult {
        val parsed = parseHostAndPort(rawHost) ?: return PinnedLanHostResult.NonLanHost
        val normalized = parsed.host
        if (normalized in BLOCKED_HOSTNAMES) return PinnedLanHostResult.NonLanHost

        DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            if (!isAllowedLanAddressBytes(bytes)) return PinnedLanHostResult.NonLanHost
            val formatted = formatPinnedIpHostAndPort(bytes, parsed.port) ?: return PinnedLanHostResult.NonLanHost
            return PinnedLanHostResult.Pinned(formatted)
        }

        if (':' in normalized) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(normalized) ?: return PinnedLanHostResult.NonLanHost
            if (!isAllowedLanAddressBytes(bytes)) return PinnedLanHostResult.NonLanHost
            val formatted = formatPinnedIpHostAndPort(bytes, parsed.port) ?: return PinnedLanHostResult.NonLanHost
            return PinnedLanHostResult.Pinned(formatted)
        }

        if (!HOSTNAME_RE.matches(normalized)) return PinnedLanHostResult.NonLanHost

        val resolved = resolver(normalized)?.takeIf { it.isNotEmpty() }
            ?: return if (LanHostAddressPolicy.isAllowedLanHostString(normalized)) {
                PinnedLanHostResult.Unresolved
            } else {
                PinnedLanHostResult.NonLanHost
            }
        if (!resolved.all { isAllowedLanAddressBytes(it) }) return PinnedLanHostResult.NonLanHost
        val chosen = resolved.firstOrNull { it.size == 4 } ?: resolved.first()
        val formatted = formatPinnedIpHostAndPort(chosen, parsed.port) ?: return PinnedLanHostResult.NonLanHost
        return PinnedLanHostResult.Pinned(formatted)
    }

    fun isAllowedLanSmbHost(host: String): Boolean =
        isAllowedLanSmbHostWithResolver(host, ::platformResolveSmbHostBytes)

    fun sanitizeShareName(raw: String): String? {
        val trimmed = raw.trim().trim('/', '\\')
        if (trimmed.isEmpty() || trimmed.length > 80) return null
        if (trimmed == "." || trimmed == ".." || ".." in trimmed) return null
        if ('/' in trimmed || '\\' in trimmed) return null
        if (FORBIDDEN_PATH_CHARS.containsMatchIn(trimmed)) return null
        return trimmed
    }

    /**
     * Sanitizes a relative SMB subdirectory path (returns `""` for root of share,
     * or `null` if any path traversal `..` or invalid SMB character is present).
     */
    fun sanitizeSubdir(raw: String): String? = sanitizePath(raw, maxSegmentLength = 120)

    private fun sanitizePath(raw: String, maxSegmentLength: Int): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/', '\\')
        val clean = ArrayList<String>(segments.size)
        for (seg in segments) {
            val part = seg.trim()
            if (part.isEmpty()) continue
            if (part == "." || part == ".." || ".." in part) return null
            if (part.length > maxSegmentLength || FORBIDDEN_PATH_CHARS.containsMatchIn(part)) return null
            clean.add(part)
        }
        return clean.joinToString("\\")
    }

    /**
     * Sanitizes a relative file path inside an SMB share (must contain at least one file segment
     * and zero `..` traversal components).
     */
    fun sanitizeRelativeFilePath(raw: String): String? {
        val clean = sanitizePath(raw, maxSegmentLength = 255) ?: return null
        return clean.takeIf { it.isNotEmpty() }
    }

    fun buildSmbUriString(relativePath: String): String? {
        val clean = sanitizeRelativeFilePath(relativePath) ?: return null
        val encodedSegments = clean.split('\\')
            .filter { it.isNotEmpty() }
            .joinToString("/") { encodeRfc3986PathSegment(it) }
        return "$SMB_URI_SCHEME://$SMB_URI_AUTHORITY/$encodedSegments"
    }

    fun parseSmbRelativePathString(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        if (uriString.any { it.code < 0x20 || it.isWhitespace() }) return null
        if (!uriString.startsWith("$SMB_URI_SCHEME://", ignoreCase = true)) return null
        val afterScheme = uriString.substring(SMB_URI_SCHEME.length + 3)
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx < 0) return null
        val rawPath = afterScheme.substring(slashIdx + 1)
            .substringBefore('?')
            .substringBefore('#')
        if (rawPath.isEmpty()) return null
        val decodedSegments = ArrayList<String>()
        for (rawSeg in rawPath.split('/')) {
            if (rawSeg.isEmpty()) continue
            val decoded = decodePercentUtf8(rawSeg) ?: return null
            decodedSegments.add(decoded)
        }
        if (decodedSegments.isEmpty()) return null
        return sanitizeRelativeFilePath(decodedSegments.joinToString("\\"))
    }

    private fun isRfc3986PathSegmentUnreserved(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~' ||
            ch == '!' || ch == '$' || ch == '&' || ch == '\'' ||
            ch == '(' || ch == ')' || ch == '*' || ch == '+' ||
            ch == ',' || ch == ';' || ch == '=' || ch == ':' || ch == '@'

    private fun encodeRfc3986PathSegment(segment: String): String {
        val bytes = segment.encodeToByteArray()
        return buildString(bytes.size) {
            for (b in bytes) {
                val c = (b.toInt() and 0xFF)
                if (c < 0x80 && isRfc3986PathSegmentUnreserved(c.toChar())) {
                    append(c.toChar())
                } else {
                    append('%')
                    append(HEX_UPPER[c ushr 4])
                    append(HEX_UPPER[c and 0x0F])
                }
            }
        }
    }

    private fun decodePercentUtf8(raw: String): String? {
        if ('%' !in raw) return raw
        val out = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                out.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                val utf8 = ch.toString().encodeToByteArray()
                for (b in utf8) out.add(b)
                i++
            }
        }
        return runCatching { out.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }

    fun sanitizeAsciiFileComponent(raw: String, maxLen: Int, fallback: String): String {
        val decomposed = platformNormalizeNfkd(raw.trim())
        val strippedMarks = buildString(decomposed.length) {
            for (ch in decomposed) {
                if (ch.category != CharCategory.NON_SPACING_MARK) append(ch)
            }
        }
        var cleaned = strippedMarks
            .replace(DISALLOWED_FILENAME_CHAR_RE, "_")
            .replace("..", "_")
            .replace(MULTI_UNDERSCORE_RE, "_")
            .trim('_', ' ', '.')
            .take(maxLen)
            .ifBlank { fallback }
        val stem = cleaned.substringBefore('.').trimEnd(' ')
        if (WIN32_RESERVED_DEVICE_RE.matches(stem)) {
            val prefixed = "rec_$cleaned"
            cleaned = if (prefixed.length <= maxLen) {
                prefixed
            } else {
                prefixed.take(maxLen).trimEnd('_', ' ', '.').ifBlank { fallback }
            }
        }
        return cleaned
    }

    internal fun sanitizeFileName(raw: String): String {
        val stripped = raw.trim().removeSuffix(".ts").removeSuffix(".TS")
        val safe = sanitizeAsciiFileComponent(
            raw = stripped,
            maxLen = 120,
            fallback = "recording_${Clock.System.now().toEpochMilliseconds()}",
        )
        return "$safe.ts"
    }

    fun testConnection(config: SmbDvrConfig): SmbTestResult =
        transport.testConnection(config)

    fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult =
        transport.deleteRecordingResult(config, relativePath)

    fun deleteRecording(config: SmbDvrConfig, relativePath: String): Boolean =
        deleteRecordingResult(config, relativePath) is SmbDeleteResult.Deleted

    fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult =
        transport.recordingSizeResult(config, relativePath)

    fun recordingByteSize(config: SmbDvrConfig, relativePath: String): Long? =
        (recordingSizeResult(config, relativePath) as? SmbSizeResult.Found)?.bytes

    fun readTextFileResult(
        config: SmbDvrConfig,
        relativePath: String,
        maxBytes: Int = 2 * 1024 * 1024,
    ): SmbTextReadResult = transport.readTextFileResult(config, relativePath, maxBytes)

    fun readTextFile(config: SmbDvrConfig, relativePath: String, maxBytes: Int = 2 * 1024 * 1024): String? =
        (readTextFileResult(config, relativePath, maxBytes) as? SmbTextReadResult.Found)?.text?.takeIf { it.isNotEmpty() }

    fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean =
        transport.writeTextFileAtomic(config, relativePath, content)

    fun withExclusiveIndexLockSession(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int = 8,
        block: (SmbIndexSession) -> Boolean,
    ): Boolean = transport.withExclusiveIndexLockSession(config, lockRelativePath, maxAttempts, block)
}
