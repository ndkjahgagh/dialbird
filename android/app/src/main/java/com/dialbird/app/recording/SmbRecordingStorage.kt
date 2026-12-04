package com.dialbird.app.recording

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import com.dialbird.app.data.config.SmbDvrConfig
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.text.Normalizer
import java.util.EnumSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class StorageSinkException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class SmbEncryptionRequiredException(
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

class SmbWriteHandle(
    val outputStream: OutputStream,
    val relativePath: String,
    private val closeAction: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { outputStream.close() }
            runCatching { closeAction() }
        }
    }
}

object SmbRecordingStorage {
    const val SMB_URI_SCHEME = "smb"
    const val SMB_URI_AUTHORITY = "dialbird-nas"
    const val DEFAULT_SMB_PORT = 445

    private const val CONNECT_TIMEOUT_SEC = 10L
    private const val SO_TIMEOUT_SEC = 15L

    private val HOSTNAME_RE = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")
    private val FORBIDDEN_PATH_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
    private val BLOCKED_HOSTNAMES = setOf(
        "localhost",
        "localhost.localdomain",
        "metadata",
        "metadata.google.internal",
        "169.254.169.254",
        "100.100.100.200",
    )
    private val AWS_IPV6_METADATA_BYTES = byteArrayOf(
        0xFD.toByte(), 0x00, 0x0E, 0xC2.toByte(),
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x02, 0x54,
    )

    /**
     * Computes a deterministic identifier for an SMB server+share target regardless of whether
     * [SmbDvrConfig.enabled] is currently true, so existing recording rows stay isolated to the
     * NAS share they were written to.
     */
    fun computeTargetId(config: SmbDvrConfig): String? {
        val parsed = parseHostAndPort(config.host) ?: return null
        val cleanShare = sanitizeShareName(config.share) ?: return null
        val canonicalHost = if (':' in parsed.host) {
            runCatching { InetAddress.getByName(parsed.host).hostAddress?.lowercase(Locale.ROOT) }.getOrNull()
                ?: parsed.host
        } else {
            parsed.host
        }
        val canonical = "$canonicalHost:${parsed.port}/${cleanShare.lowercase(Locale.ROOT)}"
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return buildString(32) {
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    internal data class ParsedHostPort(
        val host: String,
        val port: Int,
    )

    internal data class SmbSessionHandle(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
        val encrypted: Boolean,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    internal fun parseHostAndPort(rawHost: String): ParsedHostPort? {
        var trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 } ||
            '/' in trimmed || '\\' in trimmed || '@' in trimmed || '?' in trimmed || '#' in trimmed
        ) {
            return null
        }

        var port = DEFAULT_SMB_PORT
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            val inside = trimmed.substring(1, closeIdx)
            val tail = trimmed.substring(closeIdx + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) return null
                port = tail.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
            trimmed = inside
        } else {
            val firstColon = trimmed.indexOf(':')
            val lastColon = trimmed.lastIndexOf(':')
            if (firstColon > 0 && firstColon == lastColon) {
                val parsedPort = trimmed.substring(lastColon + 1).toIntOrNull()
                if (parsedPort != null && parsedPort in 1..65535) {
                    port = parsedPort
                    trimmed = trimmed.substring(0, lastColon)
                } else {
                    return null
                }
            }
        }

        val zoneIdx = trimmed.indexOf('%')
        if (zoneIdx >= 0) trimmed = trimmed.substring(0, zoneIdx)
        while (trimmed.endsWith('.')) trimmed = trimmed.dropLast(1)
        val normalized = trimmed.lowercase(Locale.US)
        if (normalized.isEmpty()) return null
        return ParsedHostPort(normalized, port)
    }

    /**
     * Strict LAN/Private-IP address guard: permits RFC1918 (10/8, 172.16/12, 192.168/16),
     * RFC6598 (100.64/10), non-metadata link-local (169.254/16, fe80::/10), and IPv6 ULA (fc00::/7).
     * Refuses public WAN IPs, loopback, unspecified, multicast, and cloud metadata endpoints.
     */
    fun isAllowedLanInetAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        if (addr is Inet4Address) {
            val b = addr.address
            if (b.size != 4) return false
            val a0 = b[0].toInt() and 0xFF
            val a1 = b[1].toInt() and 0xFF
            val a2 = b[2].toInt() and 0xFF
            val a3 = b[3].toInt() and 0xFF
            if (a0 == 0 || a0 == 127) return false
            // Block cloud metadata endpoints explicitly
            if (a0 == 169 && a1 == 254 && a2 == 169 && a3 == 254) return false
            if (a0 == 100 && a1 == 100 && a2 == 100 && a3 == 200) return false
            return when {
                a0 == 10 -> true // RFC1918 10.0.0.0/8
                a0 == 172 && a1 in 16..31 -> true // RFC1918 172.16.0.0/12
                a0 == 192 && a1 == 168 -> true // RFC1918 192.168.0.0/16
                a0 == 100 && a1 in 64..127 -> true // RFC6598 100.64.0.0/10
                a0 == 169 && a1 == 254 -> true // IPv4 link-local (excluding .169.254 metadata)
                else -> false
            }
        }
        if (addr is Inet6Address) {
            val b = addr.address
            if (b.size != 16) return false
            val isV4MappedOrCompat = (0..9).all { b[it] == 0.toByte() } &&
                ((b[10] == 0xff.toByte() && b[11] == 0xff.toByte()) ||
                    (b[10] == 0.toByte() && b[11] == 0.toByte()))
            if (isV4MappedOrCompat) {
                val v4 = byteArrayOf(b[12], b[13], b[14], b[15])
                val v4Addr = runCatching { InetAddress.getByAddress(v4) }.getOrNull() ?: return false
                return isAllowedLanInetAddress(v4Addr)
            }
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            // Block exact AWS IPv6 IMDS endpoint fd00:ec2::254 (/128) without blocking unrelated ULA subnets.
            if (b.contentEquals(AWS_IPV6_METADATA_BYTES)) return false
            // fc00::/7 (Unique Local Address) or fe80::/10 (Link-Local)
            return (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)
        }
        return false
    }

    /**
     * Validates that [host] refers exclusively to a private LAN IP, private IPv6, link-local,
     * `.local` mDNS host, or single-label LAN hostname (or a hostname resolving solely to LAN IPs).
     * Strictly rejects public WAN IP addresses and non-LAN domains.
     */
    fun isAllowedLanSmbHost(
        host: String,
        resolver: (String) -> Array<InetAddress>? = { h -> runCatching { InetAddress.getAllByName(h) }.getOrNull() },
    ): Boolean {
        val parsed = parseHostAndPort(host) ?: return false
        val normalized = parsed.host
        if (normalized in BLOCKED_HOSTNAMES) return false

        // Reject decimal/hex/octal/dotted IPv4 literals unless strictly LAN-private
        parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return false
            return isAllowedLanInetAddress(addr)
        }

        // Reject IPv6 literals unless strictly LAN-private
        if (':' in normalized) {
            val addr = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
            return isAllowedLanInetAddress(addr)
        }

        if (!HOSTNAME_RE.matches(normalized)) return false

        val isLocalMdns = normalized.endsWith(".local") && normalized.length > ".local".length
        val isSingleLabelLan = '.' !in normalized && normalized.any { it in 'a'..'z' }

        val resolved = resolver(normalized)
        if (resolved != null && resolved.isNotEmpty()) {
            return resolved.all { isAllowedLanInetAddress(it) }
        }
        return isLocalMdns || isSingleLabelLan
    }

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
    fun sanitizeSubdir(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/', '\\')
        val clean = ArrayList<String>(segments.size)
        for (seg in segments) {
            val part = seg.trim()
            if (part.isEmpty()) continue
            if (part == "." || part == ".." || ".." in part) return null
            if (part.length > 120 || FORBIDDEN_PATH_CHARS.containsMatchIn(part)) return null
            clean.add(part)
        }
        return clean.joinToString("\\")
    }

    /**
     * Sanitizes a relative file path inside an SMB share (must contain at least one file segment
     * and zero `..` traversal components).
     */
    fun sanitizeRelativeFilePath(raw: String): String? {
        val clean = sanitizeSubdir(raw) ?: return null
        return clean.takeIf { it.isNotEmpty() }
    }

    fun buildSmbUri(relativePath: String): Uri? {
        val clean = sanitizeRelativeFilePath(relativePath) ?: return null
        val builder = Uri.Builder()
            .scheme(SMB_URI_SCHEME)
            .authority(SMB_URI_AUTHORITY)
        for (seg in clean.split('\\')) {
            if (seg.isNotEmpty()) builder.appendPath(seg)
        }
        return builder.build()
    }

    fun parseSmbRelativePath(uri: Uri?): String? {
        if (uri == null || !uri.scheme.equals(SMB_URI_SCHEME, ignoreCase = true)) return null
        val segments = uri.pathSegments
        if (segments.isEmpty()) return null
        return sanitizeRelativeFilePath(segments.joinToString("\\"))
    }

    private fun resolveVerifiedLanTarget(rawHost: String): Pair<String, Int>? {
        val parsed = parseHostAndPort(rawHost) ?: return null
        val normalized = parsed.host
        if (normalized in BLOCKED_HOSTNAMES) return null

        parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return null
            if (!isAllowedLanInetAddress(addr)) return null
            return (addr.hostAddress ?: return null) to parsed.port
        }
        if (':' in normalized) {
            val addr = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return null
            if (!isAllowedLanInetAddress(addr)) return null
            return (addr.hostAddress ?: return null) to parsed.port
        }
        if (!HOSTNAME_RE.matches(normalized)) return null
        val resolved = try {
            InetAddress.getAllByName(normalized)
        } catch (e: UnknownHostException) {
            throw e
        } catch (_: Exception) {
            null
        }?.takeIf { it.isNotEmpty() } ?: throw UnknownHostException(normalized)
        if (!resolved.all { isAllowedLanInetAddress(it) }) return null
        val chosen = resolved.firstOrNull { it is Inet4Address } ?: resolved.first()
        return (chosen.hostAddress ?: return null) to parsed.port
    }

    internal fun buildSmbConfig(encryptData: Boolean): SmbConfig {
        val builder = SmbConfig.builder()
            .withTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withSoTimeout(SO_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withEncryptData(encryptData)
            .withDfsEnabled(false)
        if (encryptData) {
            builder.withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
        }
        return builder.build()
    }

    private fun buildSmbClient(encryptData: Boolean): SMBClient = SMBClient(buildSmbConfig(encryptData))

    internal fun isNonEncryptionFailure(error: Throwable): Boolean {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        if (chain.any { it is SmbEncryptionRequiredException }) return false
        for (t in chain) {
            if (t is ConnectException || t is SocketTimeoutException ||
                t is NoRouteToHostException || t is UnknownHostException
            ) {
                return true
            }
            if (t is SMBApiException) {
                val status = t.status
                val code = t.statusCode
                if (status == NtStatus.STATUS_LOGON_FAILURE ||
                    status == NtStatus.STATUS_ACCOUNT_DISABLED ||
                    status == NtStatus.STATUS_BAD_NETWORK_NAME ||
                    status == NtStatus.STATUS_ACCESS_DENIED ||
                    code == 0xC000006AL || // STATUS_WRONG_PASSWORD
                    code == 0xC0000234L    // STATUS_ACCOUNT_LOCKED_OUT
                ) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Connects to the verified LAN SMB server requiring verified SMB3 transport encryption by default.
     * When [SmbDvrConfig.allowUnencryptedSmb2Fallback] is explicitly enabled by the user for legacy
     * SMB 2.x/guest LAN shares, retries once without encryption strictly on the verified private LAN IP.
     */
    private fun connectAndAuthenticate(config: SmbDvrConfig): SmbSessionHandle {
        val cleanShare = sanitizeShareName(config.share)
            ?: throw IOException("Invalid SMB share name")
        val target = resolveVerifiedLanTarget(config.host)
            ?: throw IOException("SMB host is not a reachable private LAN address")
        val (verifiedIp, port) = target

        fun openWithEncryption(encryptData: Boolean): SmbSessionHandle {
            val client = buildSmbClient(encryptData)
            var connection: Connection? = null
            var session: Session? = null
            var share: DiskShare? = null
            try {
                connection = try {
                    client.connect(verifiedIp, port)
                } catch (connErr: Exception) {
                    if (encryptData && !isNonEncryptionFailure(connErr)) {
                        throw SmbEncryptionRequiredException("SMB3 encrypted connect failed", connErr)
                    }
                    throw connErr
                }
                val dialect = connection.negotiatedProtocol.dialect
                val connSupportsEnc = connection.connectionContext.supportsEncryption()
                if (encryptData && (!dialect.isSmb3x || !connSupportsEnc)) {
                    throw SmbEncryptionRequiredException(
                        "SMB server negotiated $dialect without SMB3 encryption capability"
                    )
                }
                val auth = if (config.username.isBlank()) {
                    AuthenticationContext.guest()
                } else {
                    AuthenticationContext(
                        config.username.trim(),
                        config.password.toCharArray(),
                        config.domain.trim(),
                    )
                }
                session = try {
                    connection.authenticate(auth)
                } catch (authErr: Exception) {
                    if (encryptData && !isNonEncryptionFailure(authErr)) {
                        throw SmbEncryptionRequiredException("SMB3 session setup failed", authErr)
                    }
                    throw authErr
                }
                val actuallyEncrypted = dialect.isSmb3x && connSupportsEnc && session.shouldEncryptData()
                if (encryptData && !actuallyEncrypted) {
                    throw SmbEncryptionRequiredException(
                        "SMB session did not negotiate transport encryption"
                    )
                }
                val connected = session.connectShare(cleanShare)
                share = connected as? DiskShare
                    ?: throw IOException("SMB target is not a disk share")
                return SmbSessionHandle(client, connection, session, share, actuallyEncrypted)
            } catch (e: Exception) {
                runCatching { share?.close() }
                runCatching { session?.close() }
                runCatching { connection?.close() }
                runCatching { client.close() }
                throw e
            }
        }

        return try {
            openWithEncryption(encryptData = true)
        } catch (encryptedErr: Exception) {
            if (isNonEncryptionFailure(encryptedErr) || !config.allowUnencryptedSmb2Fallback) {
                throw encryptedErr
            }
            // Opt-in fallback to unencrypted LAN SMB2 when user explicitly enabled legacy NAS compatibility.
            try {
                openWithEncryption(encryptData = false)
            } catch (fallbackErr: Exception) {
                fallbackErr.addSuppressed(encryptedErr)
                throw fallbackErr
            }
        }
    }

    private fun ensureDirectoryPath(share: DiskShare, cleanSubdir: String) {
        if (cleanSubdir.isEmpty()) return
        val segments = cleanSubdir.split('\\').filter { it.isNotEmpty() }
        val built = StringBuilder()
        for (seg in segments) {
            if (built.isNotEmpty()) built.append('\\')
            built.append(seg)
            val cur = built.toString()
            if (!share.folderExists(cur)) {
                share.mkdir(cur)
            }
        }
    }

    private val NON_ASCII_COMBINING_RE = Regex("""\p{Mn}+""")
    private val DISALLOWED_FILENAME_CHAR_RE = Regex("""[^A-Za-z0-9._\- ()]+""")
    private val MULTI_UNDERSCORE_RE = Regex("""_+""")

    internal fun sanitizeAsciiFileComponent(raw: String, maxLen: Int, fallback: String): String {
        val decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKD)
            .replace(NON_ASCII_COMBINING_RE, "")
        return decomposed
            .replace(DISALLOWED_FILENAME_CHAR_RE, "_")
            .replace("..", "_")
            .replace(MULTI_UNDERSCORE_RE, "_")
            .trim('_', ' ', '.')
            .take(maxLen)
            .ifBlank { fallback }
    }

    private fun sanitizeFileName(raw: String): String {
        val stripped = raw.trim().removeSuffix(".ts").removeSuffix(".TS")
        val safe = sanitizeAsciiFileComponent(
            raw = stripped,
            maxLen = 120,
            fallback = "recording_${System.currentTimeMillis()}",
        )
        return "$safe.ts"
    }

    fun testConnection(config: SmbDvrConfig): SmbTestResult {
        if (config.host.isBlank() || config.share.isBlank()) {
            return SmbTestResult(ok = false, detail = "Enter a LAN host and share name.", errorCode = "MISSING_FIELDS")
        }
        if (!isAllowedLanSmbHost(config.host)) {
            return SmbTestResult(
                ok = false,
                detail = "Only private LAN IP addresses or local hostnames are allowed for SMB/NAS.",
                errorCode = "NON_LAN_HOST",
            )
        }
        val cleanShare = sanitizeShareName(config.share)
            ?: return SmbTestResult(ok = false, detail = "Invalid share name.", errorCode = "INVALID_SHARE")
        val cleanSubdir = sanitizeSubdir(config.subdir)
            ?: return SmbTestResult(ok = false, detail = "Invalid subfolder path.", errorCode = "INVALID_SUBDIR")

        return try {
            connectAndAuthenticate(config.copy(share = cleanShare, subdir = cleanSubdir)).use { handle ->
                ensureDirectoryPath(handle.share, cleanSubdir)
                val probeName = ".dialbird_probe_${UUID.randomUUID().toString().take(8)}"
                val probePath = if (cleanSubdir.isEmpty()) probeName else "$cleanSubdir\\$probeName"
                var probeFile: SmbFile? = null
                try {
                    probeFile = handle.share.openFile(
                        probePath,
                        EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                        EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
                        SMB2CreateDisposition.FILE_OVERWRITE_IF,
                        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                    )
                    probeFile.outputStream.use { out ->
                        out.write("dialbird".toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }
                } finally {
                    runCatching { probeFile?.close() }
                    runCatching {
                        if (handle.share.fileExists(probePath)) {
                            handle.share.rm(probePath)
                        }
                    }
                }
                val modeLabel = if (handle.encrypted) "SMB3 encrypted" else "SMB2 LAN"
                SmbTestResult(
                    ok = true,
                    encrypted = handle.encrypted,
                    detail = "Connected ($modeLabel) and verified write access to /$cleanShare" +
                        if (cleanSubdir.isNotEmpty()) "/${cleanSubdir.replace('\\', '/')}" else "",
                )
            }
        } catch (e: Exception) {
            val code = classifyTestErrorCode(e, allowFallback = config.allowUnencryptedSmb2Fallback)
            SmbTestResult(
                ok = false,
                detail = safeUserErrorMessage(code),
                errorCode = code,
            )
        }
    }

    internal fun classifyTestErrorCode(error: Throwable, allowFallback: Boolean = true): String {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        if (chain.any { it is SmbEncryptionRequiredException }) return "ENCRYPTION_REQUIRED"
        for (t in chain) {
            if (t is SMBApiException) {
                return when {
                    t.status == NtStatus.STATUS_LOGON_FAILURE || t.statusCode == 0xC000006AL || t.statusCode == 0xC0000234L -> "AUTH_FAILED"
                    t.status == NtStatus.STATUS_ACCESS_DENIED -> "ACCESS_DENIED"
                    t.status == NtStatus.STATUS_BAD_NETWORK_NAME -> "SHARE_NOT_FOUND"
                    else -> "SMB_ERROR"
                }
            }
            if (t is UnknownHostException) return "HOST_UNRESOLVED"
            if (t is SocketTimeoutException) return "TIMEOUT"
            if (t is ConnectException || t is NoRouteToHostException) return "UNREACHABLE"
        }
        return "SMB_ERROR"
    }

    private fun safeUserErrorMessage(errorCode: String): String = when (errorCode) {
        "AUTH_FAILED" -> "Authentication failed. Check username and password."
        "ACCESS_DENIED" -> "Write permission denied on this share or folder."
        "SHARE_NOT_FOUND" -> "Share not found on the NAS."
        "HOST_UNRESOLVED" -> "Could not resolve LAN host name."
        "TIMEOUT" -> "Connection to NAS timed out."
        "UNREACHABLE" -> "Could not reach NAS on the local network."
        "ENCRYPTION_REQUIRED" -> "NAS rejected SMB3 encryption. Enable SMB3 encryption on your NAS or enable legacy SMB2 LAN compatibility."
        else -> "Could not connect to SMB/NAS share."
    }

    private const val MAX_WRITE_RECONNECTS = 3
    private const val SMB_STAGE_BUFFER_BYTES = 64 * 1024

    fun openRecordingOutputStream(config: SmbDvrConfig, fileName: String): SmbWriteHandle? {
        if (!config.isConfigured || !isAllowedLanSmbHost(config.host)) return null
        val cleanShare = sanitizeShareName(config.share) ?: return null
        val cleanSubdir = sanitizeSubdir(config.subdir) ?: return null
        val safeName = sanitizeFileName(fileName)
        val relativePath = if (cleanSubdir.isEmpty()) safeName else "$cleanSubdir\\$safeName"
        val normalizedCfg = config.copy(share = cleanShare, subdir = cleanSubdir)

        data class ActiveSmbSink(
            val session: SmbSessionHandle,
            val file: SmbFile,
        ) {
            fun closeQuietly() {
                runCatching { file.close() }
                runCatching { session.close() }
            }
        }

        var committedOffset = 0L

        fun openSink(reopen: Boolean): ActiveSmbSink {
            var sessionHandle: SmbSessionHandle? = null
            var smbFile: SmbFile? = null
            try {
                sessionHandle = connectAndAuthenticate(normalizedCfg)
                ensureDirectoryPath(sessionHandle.share, cleanSubdir)
                // Write strictly via positional offsets (no FILE_APPEND_DATA) so reconnect replay is idempotent.
                val access = EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ, AccessMask.DELETE)
                val disposition = if (reopen) {
                    SMB2CreateDisposition.FILE_OPEN
                } else {
                    SMB2CreateDisposition.FILE_OVERWRITE_IF
                }
                smbFile = sessionHandle.share.openFile(
                    relativePath,
                    access,
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                    disposition,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                )
                if (reopen) {
                    val existingExtent = smbFile.fileInformation.standardInformation.endOfFile
                    if (existingExtent < committedOffset) {
                        throw StorageSinkException(
                            "SMB recording file truncated during reconnect (expected >= $committedOffset, got $existingExtent)",
                        )
                    }
                }
                return ActiveSmbSink(sessionHandle, smbFile)
            } catch (e: Exception) {
                runCatching { smbFile?.close() }
                runCatching { sessionHandle?.close() }
                throw e
            }
        }

        val initialSink = runCatching { openSink(reopen = false) }.getOrNull() ?: return null
        val ioLock = Any()
        var currentSink: ActiveSmbSink? = initialSink
        val stageBuf = ByteArray(SMB_STAGE_BUFFER_BYTES)
        var stageLen = 0
        var reconnectCount = 0
        val closedFlag = AtomicBoolean(false)

        val releaseAll = {
            if (closedFlag.compareAndSet(false, true)) {
                synchronized(ioLock) {
                    currentSink?.closeQuietly()
                    currentSink = null
                }
            }
        }

        fun writePositionalWithReconnectLocked(src: ByteArray, srcOffset: Int, length: Int) {
            var curOff = srcOffset
            var remaining = length
            while (remaining > 0) {
                if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                val sink = currentSink ?: throw StorageSinkException("SMB recording handle unavailable")
                val chunkLen = minOf(remaining, SMB_STAGE_BUFFER_BYTES)
                try {
                    val nLong = sink.file.write(src, committedOffset, curOff, chunkLen)
                    if (nLong <= 0L) throw IOException("SMB positional write returned $nLong bytes")
                    val n = nLong.toInt()
                    committedOffset += nLong
                    curOff += n
                    remaining -= n
                } catch (firstErr: Exception) {
                    if (closedFlag.get() || reconnectCount >= MAX_WRITE_RECONNECTS) {
                        throw StorageSinkException("SMB recording write failed", firstErr)
                    }
                    // Bounded reconnect and idempotent positional replay at the exact uncommitted offset.
                    sink.closeQuietly()
                    currentSink = null
                    reconnectCount++
                    runCatching { Thread.sleep(400L * reconnectCount) }
                    val reconnected = try {
                        openSink(reopen = true).also { currentSink = it }
                    } catch (reErr: Exception) {
                        reErr.addSuppressed(firstErr)
                        throw StorageSinkException("SMB reconnect failed", reErr)
                    }
                    try {
                        val nLong = reconnected.file.write(src, committedOffset, curOff, chunkLen)
                        if (nLong <= 0L) throw IOException("SMB positional write after reconnect returned $nLong bytes")
                        val n = nLong.toInt()
                        committedOffset += nLong
                        curOff += n
                        remaining -= n
                    } catch (retryErr: Exception) {
                        retryErr.addSuppressed(firstErr)
                        throw StorageSinkException("SMB write failed after reconnect", retryErr)
                    }
                }
            }
        }

        fun flushStageLocked() {
            if (stageLen <= 0) return
            val count = stageLen
            writePositionalWithReconnectLocked(stageBuf, 0, count)
            stageLen = 0
        }

        val guardedOut = object : OutputStream() {
            override fun write(b: Int) {
                synchronized(ioLock) {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    if (stageLen >= stageBuf.size) flushStageLocked()
                    stageBuf[stageLen++] = b.toByte()
                }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
                if (len == 0) return
                synchronized(ioLock) {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    var curOff = off
                    var remaining = len
                    if (stageLen > 0) {
                        val space = stageBuf.size - stageLen
                        val take = minOf(remaining, space)
                        System.arraycopy(b, curOff, stageBuf, stageLen, take)
                        stageLen += take
                        curOff += take
                        remaining -= take
                        if (stageLen >= stageBuf.size) {
                            flushStageLocked()
                        }
                    }
                    if (remaining >= stageBuf.size) {
                        val directLen = remaining - (remaining % stageBuf.size)
                        writePositionalWithReconnectLocked(b, curOff, directLen)
                        curOff += directLen
                        remaining -= directLen
                    }
                    if (remaining > 0) {
                        System.arraycopy(b, curOff, stageBuf, stageLen, remaining)
                        stageLen += remaining
                    }
                }
            }

            override fun flush() {
                synchronized(ioLock) {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    flushStageLocked()
                }
            }

            override fun close() {
                if (!closedFlag.get()) {
                    runCatching {
                        synchronized(ioLock) {
                            if (!closedFlag.get()) flushStageLocked()
                        }
                    }
                }
                releaseAll()
            }
        }
        return SmbWriteHandle(
            outputStream = guardedOut,
            relativePath = relativePath,
            closeAction = releaseAll,
        )
    }

    fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) {
            return SmbDeleteResult.Failed("INVALID_CONFIG")
        }
        val cleanPath = sanitizeRelativeFilePath(relativePath)
            ?: return SmbDeleteResult.Failed("INVALID_PATH")
        return try {
            connectAndAuthenticate(config).use { handle ->
                if (!handle.share.fileExists(cleanPath)) {
                    return@use SmbDeleteResult.NotFound
                }
                handle.share.rm(cleanPath)
                SmbDeleteResult.Deleted
            }
        } catch (e: Exception) {
            val notFound = generateSequence<Throwable>(e) { it.cause }.take(6).any {
                it is SMBApiException &&
                    (it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)
            }
            if (notFound) SmbDeleteResult.NotFound
            else SmbDeleteResult.Failed(classifyTestErrorCode(e, allowFallback = config.allowUnencryptedSmb2Fallback))
        }
    }

    fun deleteRecording(config: SmbDvrConfig, relativePath: String): Boolean =
        deleteRecordingResult(config, relativePath) is SmbDeleteResult.Deleted

    fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) {
            return SmbSizeResult.Unreachable
        }
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return SmbSizeResult.NotFound
        return try {
            connectAndAuthenticate(config).use { handle ->
                if (!handle.share.fileExists(cleanPath)) return@use SmbSizeResult.NotFound
                val bytes = handle.share.getFileInformation(cleanPath).standardInformation.endOfFile
                SmbSizeResult.Found(bytes)
            }
        } catch (e: Exception) {
            val notFound = generateSequence<Throwable>(e) { it.cause }.take(6).any {
                it is SMBApiException &&
                    (it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)
            }
            if (notFound) SmbSizeResult.NotFound else SmbSizeResult.Unreachable
        }
    }

    fun recordingByteSize(config: SmbDvrConfig, relativePath: String): Long? =
        (recordingSizeResult(config, relativePath) as? SmbSizeResult.Found)?.bytes

    internal fun readTextFileResult(
        share: DiskShare,
        cleanPath: String,
        maxBytes: Int = 2 * 1024 * 1024,
    ): SmbTextReadResult {
        return try {
            if (!share.fileExists(cleanPath)) return SmbTextReadResult.NotFound
            share.openFile(
                cleanPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            ).use { file ->
                val len = file.fileInformation.standardInformation.endOfFile
                if (len <= 0L) return SmbTextReadResult.Found("")
                if (len > maxBytes.toLong()) return SmbTextReadResult.ReadError
                val out = java.io.ByteArrayOutputStream(len.toInt())
                val buf = ByteArray(16 * 1024)
                var offset = 0L
                while (offset < len) {
                    val toRead = minOf(buf.size.toLong(), len - offset).toInt()
                    val n = file.read(buf, offset, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    offset += n.toLong()
                }
                SmbTextReadResult.Found(String(out.toByteArray(), Charsets.UTF_8))
            }
        } catch (e: Exception) {
            val notFound = generateSequence<Throwable>(e) { it.cause }.take(6).any {
                it is SMBApiException &&
                    (it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)
            }
            if (notFound) SmbTextReadResult.NotFound else SmbTextReadResult.ReadError
        }
    }

    fun readTextFileResult(
        config: SmbDvrConfig,
        relativePath: String,
        maxBytes: Int = 2 * 1024 * 1024,
    ): SmbTextReadResult {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) {
            return SmbTextReadResult.ReadError
        }
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return SmbTextReadResult.NotFound
        return try {
            connectAndAuthenticate(config).use { handle ->
                readTextFileResult(handle.share, cleanPath, maxBytes)
            }
        } catch (e: Exception) {
            val notFound = generateSequence<Throwable>(e) { it.cause }.take(6).any {
                it is SMBApiException &&
                    (it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)
            }
            if (notFound) SmbTextReadResult.NotFound else SmbTextReadResult.ReadError
        }
    }

    fun readTextFile(config: SmbDvrConfig, relativePath: String, maxBytes: Int = 2 * 1024 * 1024): String? =
        (readTextFileResult(config, relativePath, maxBytes) as? SmbTextReadResult.Found)?.text?.takeIf { it.isNotEmpty() }

    /**
     * Acquires a server-enforced exclusive SMB lock by holding an open handle on [lockRelativePath]
     * with empty [SMB2ShareAccess] (`FILE_OPEN_IF`, never deleted) across the entire [block] on a
     * single [DiskShare] session. If a peer crashes or drops TCP, the SMB server releases the lock
     * handle immediately without relying on wall-clock timestamps.
     */
    internal fun <T> withExclusiveIndexLock(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int = 8,
        block: (DiskShare) -> T,
    ): T? {
        if (!config.isConfigured || !isAllowedLanSmbHost(config.host)) return null
        val cleanLock = sanitizeRelativeFilePath(lockRelativePath) ?: return null
        val parentDir = cleanLock.substringBeforeLast('\\', "")
        return try {
            connectAndAuthenticate(config).use { handle ->
                ensureDirectoryPath(handle.share, parentDir)
                var lockFile: SmbFile? = null
                try {
                    for (attempt in 0 until maxAttempts) {
                        try {
                            lockFile = handle.share.openFile(
                                cleanLock,
                                EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                                EnumSet.noneOf(SMB2ShareAccess::class.java),
                                SMB2CreateDisposition.FILE_OPEN_IF,
                                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                            )
                            break
                        } catch (e: SMBApiException) {
                            if (e.status != NtStatus.STATUS_SHARING_VIOLATION &&
                                e.status != NtStatus.STATUS_LOCK_NOT_GRANTED &&
                                e.status != NtStatus.STATUS_DELETE_PENDING
                            ) {
                                throw e
                            }
                            if (attempt + 1 >= maxAttempts) return@use null
                            runCatching { Thread.sleep(100L + (attempt * 120L)) }
                        }
                    }
                    if (lockFile == null) return@use null
                    block(handle.share)
                } finally {
                    runCatching { lockFile?.close() }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun <T> withAdvisoryLock(
        config: SmbDvrConfig,
        lockRelativePath: String,
        @Suppress("UNUSED_PARAMETER") staleMs: Long = 30_000L,
        maxAttempts: Int = 8,
        block: () -> T,
    ): T? = withExclusiveIndexLock(config, lockRelativePath, maxAttempts = maxAttempts) { block() }

    internal fun writeTextFileAtomic(share: DiskShare, cleanPath: String, content: String): Boolean {
        val parentDir = cleanPath.substringBeforeLast('\\', "")
        val tmpPath = "$cleanPath.${UUID.randomUUID().toString().take(8)}.tmp"
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > 2 * 1024 * 1024) return false
        return try {
            ensureDirectoryPath(share, parentDir)
            var renamed = false
            try {
                share.openFile(
                    tmpPath,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
                    SMB2CreateDisposition.FILE_OVERWRITE_IF,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                ).use { tmpFile ->
                    var off = 0
                    while (off < bytes.size) {
                        val chunk = minOf(SMB_STAGE_BUFFER_BYTES, bytes.size - off)
                        val writtenLong = tmpFile.write(bytes, off.toLong(), off, chunk)
                        if (writtenLong <= 0L) throw IOException("Short SMB write to temp file")
                        off += writtenLong.toInt()
                    }
                    tmpFile.rename(cleanPath, true)
                    renamed = true
                }
                true
            } finally {
                if (!renamed) {
                    runCatching { if (share.fileExists(tmpPath)) share.rm(tmpPath) }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
        if (!config.isConfigured || !isAllowedLanSmbHost(config.host)) return false
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return false
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                writeTextFileAtomic(handle.share, cleanPath, content)
            }
        }.getOrDefault(false)
    }

    internal fun openReadSession(config: SmbDvrConfig, relativePath: String): ReadHandle {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) {
            throw IOException("SMB storage is not configured on a valid LAN host")
        }
        val cleanPath = sanitizeRelativeFilePath(relativePath)
            ?: throw IOException("Invalid SMB recording path")
        var sessionHandle: SmbSessionHandle? = null
        var smbFile: SmbFile? = null
        try {
            sessionHandle = connectAndAuthenticate(config)
            smbFile = sessionHandle.share.openFile(
                cleanPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            )
            val fileLength = smbFile.fileInformation.standardInformation.endOfFile
            return ReadHandle(sessionHandle, smbFile, fileLength)
        } catch (e: Exception) {
            runCatching { smbFile?.close() }
            runCatching { sessionHandle?.close() }
            if (e is IOException) throw e
            throw IOException("Could not open SMB recording for playback", e)
        }
    }

    internal class ReadHandle(
        private val sessionHandle: SmbSessionHandle,
        val file: SmbFile,
        val fileLength: Long,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { file.close() }
            runCatching { sessionHandle.close() }
        }
    }

    private fun parseFlexibleIpv4Literal(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val p = parts[i]
            val parsed = when {
                p.startsWith("0x", ignoreCase = true) -> p.substring(2).takeIf { it.isNotEmpty() }?.toLongOrNull(16)
                p.length > 1 && p.startsWith("0") -> p.toLongOrNull(8)
                else -> p.toLongOrNull(10)
            } ?: return null
            if (parsed < 0L || parsed > 0xFFFFFFFFL) return null
            nums[i] = parsed
        }
        val combined = when (nums.size) {
            1 -> nums[0]
            2 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFFFFFF) return null
                (nums[0] shl 24) or nums[1]
            }
            3 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFF || nums[2] > 0xFFFF) return null
                (nums[0] shl 24) or (nums[1] shl 16) or nums[2]
            }
            4 -> {
                if (nums.any { it > 0xFF }) return null
                (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
            }
            else -> return null
        }
        return byteArrayOf(
            ((combined ushr 24) and 0xFF).toByte(),
            ((combined ushr 16) and 0xFF).toByte(),
            ((combined ushr 8) and 0xFF).toByte(),
            (combined and 0xFF).toByte(),
        )
    }
}

@UnstableApi
class SmbMedia3DataSource(
    private val configProvider: () -> SmbDvrConfig,
    private val relativePath: String? = null,
    private val expectedTargetId: String? = null,
    private val isGrowingProvider: () -> Boolean = { false },
) : BaseDataSource(/* isNetwork = */ true) {

    constructor(config: SmbDvrConfig, relativePath: String) : this({ config }, relativePath)

    private var currentUri: Uri? = null
    private var readHandle: SmbRecordingStorage.ReadHandle? = null
    private var currentOffset: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val targetPath = relativePath?.takeIf { it.isNotBlank() }
            ?: SmbRecordingStorage.parseSmbRelativePath(dataSpec.uri)
            ?: throw IOException("Missing SMB recording path")
        val cfg = configProvider()
        if (!expectedTargetId.isNullOrBlank()) {
            val actualTarget = SmbRecordingStorage.computeTargetId(cfg)
            if (actualTarget != expectedTargetId) {
                throw IOException("SMB target changed since recording was created")
            }
        }
        val handle = SmbRecordingStorage.openReadSession(cfg, targetPath)
        val fileLen = handle.fileLength
        if (dataSpec.position < 0L || (fileLen >= 0L && dataSpec.position > fileLen)) {
            handle.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        readHandle = handle
        currentOffset = dataSpec.position
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() && fileLen >= 0L ->
                minOf(dataSpec.length, (fileLen - currentOffset).coerceAtLeast(0L))
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            fileLen >= 0L -> (fileLen - currentOffset).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val handle = readHandle ?: throw IOException("SMB data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(length.toLong(), bytesRemaining).toInt()
            }
            val bytesRead = try {
                handle.file.read(buffer, currentOffset, offset, toRead)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_END_OF_FILE) {
                    0
                } else {
                    throw IOException("SMB read error", e)
                }
            } catch (e: Exception) {
                if (closedFlag) return C.RESULT_END_OF_INPUT
                if (e is IOException) throw e
                throw IOException("SMB read error", e)
            }
            if (bytesRead > 0) {
                currentOffset += bytesRead.toLong()
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - bytesRead.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(bytesRead)
                return bytesRead
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val handle = readHandle
        readHandle = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
    }
}

@UnstableApi
class SmbDataSourceFactory(
    private val configProvider: () -> SmbDvrConfig,
    private val relativePath: String? = null,
    private val expectedTargetId: String? = null,
    private val isGrowingProvider: () -> Boolean = { false },
) : DataSource.Factory {
    constructor(config: SmbDvrConfig, relativePath: String? = null) : this({ config }, relativePath)

    override fun createDataSource(): DataSource = SmbMedia3DataSource(
        configProvider = configProvider,
        relativePath = relativePath,
        expectedTargetId = expectedTargetId,
        isGrowingProvider = isGrowingProvider,
    )
}

@UnstableApi
internal class GrowingFileDataSource(
    private val isGrowingProvider: () -> Boolean,
) : BaseDataSource(/* isNetwork = */ false) {
    private var currentUri: Uri? = null
    private var raf: RandomAccessFile? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val path = dataSpec.uri.path ?: throw IOException("Missing local recording path")
        val file = File(path)
        val handle = RandomAccessFile(file, "r")
        val len = handle.length()
        if (dataSpec.position < 0L || dataSpec.position > len) {
            handle.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        handle.seek(dataSpec.position)
        raf = handle
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() -> minOf(dataSpec.length, (len - dataSpec.position).coerceAtLeast(0L))
            else -> (len - dataSpec.position).coerceAtLeast(0L)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val handle = raf ?: throw IOException("Growing file data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), bytesRemaining).toInt()
            val n = handle.read(buffer, offset, toRead)
            if (n > 0) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - n.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(n)
                return n
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            if (!SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile(currentUri?.path)) {
                // Capture rotated to a newer part (e.g. stream-1.ts); drain any final flushed bytes and return EOF immediately.
                val finalRead = handle.read(buffer, offset, toRead)
                if (finalRead > 0) {
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                        bytesRemaining = (bytesRemaining - finalRead.toLong()).coerceAtLeast(0L)
                    }
                    bytesTransferred(finalRead)
                    return finalRead
                }
                return C.RESULT_END_OF_INPUT
            }
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val handle = raf
        raf = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
    }
}

@UnstableApi
internal class GrowingSafDataSource(
    private val context: Context,
    private val isGrowingProvider: () -> Boolean,
) : BaseDataSource(/* isNetwork = */ false) {
    private var currentUri: Uri? = null
    private var pfd: android.os.ParcelFileDescriptor? = null
    private var input: FileInputStream? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val descriptor = context.contentResolver.openFileDescriptor(dataSpec.uri, "r")
            ?: throw IOException("Unable to open SAF recording descriptor")
        val fis = FileInputStream(descriptor.fileDescriptor)
        if (dataSpec.position > 0L) {
            try {
                fis.channel.position(dataSpec.position)
            } catch (e: Exception) {
                runCatching { fis.close() }
                runCatching { descriptor.close() }
                throw IOException("Unable to seek SAF recording descriptor", e)
            }
        }
        pfd = descriptor
        input = fis
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            descriptor.statSize >= 0L -> (descriptor.statSize - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val stream = input ?: throw IOException("SAF data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), bytesRemaining).toInt()
            val n = stream.read(buffer, offset, toRead)
            if (n > 0) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - n.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(n)
                return n
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val s = input
        val d = pfd
        input = null
        pfd = null
        runCatching { s?.close() }
        runCatching { d?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
    }
}

/**
 * Routes `smb://` URIs to [smbDataSourceFactory], actively growing local/SAF `.ts` captures to
 * growing-aware data sources, and all other URIs (including HLS `.m3u8` and completed files) to
 * Media3's [DefaultDataSource].
 */
@UnstableApi
class SavedRecordingDataSourceFactory(
    private val context: Context,
    private val smbDataSourceFactory: DataSource.Factory? = null,
    private val isGrowingProvider: () -> Boolean = { false },
    private val httpDataSourceFactory: DataSource.Factory? = null,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(
        appContext = context.applicationContext,
        defaultSource = DefaultDataSource.Factory(context.applicationContext).createDataSource(),
        smbSourceFactory = smbDataSourceFactory,
        isGrowingProvider = isGrowingProvider,
        httpSourceFactory = httpDataSourceFactory,
    )

    private class RoutingDataSource(
        private val appContext: Context,
        private val defaultSource: DataSource,
        private val smbSourceFactory: DataSource.Factory?,
        private val isGrowingProvider: () -> Boolean,
        private val httpSourceFactory: DataSource.Factory?,
    ) : DataSource {
        private val transferListeners = mutableListOf<TransferListener>()
        private var smbSource: DataSource? = null
        private var httpSource: DataSource? = null
        private var growingFileSource: DataSource? = null
        private var growingSafSource: DataSource? = null
        private var activeSource: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            defaultSource.addTransferListener(transferListener)
            smbSource?.addTransferListener(transferListener)
            httpSource?.addTransferListener(transferListener)
            growingFileSource?.addTransferListener(transferListener)
            growingSafSource?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme
            val target = when {
                scheme.equals(SmbRecordingStorage.SMB_URI_SCHEME, ignoreCase = true) -> {
                    val factory = smbSourceFactory ?: throw IOException("SMB playback source is unavailable")
                    smbSource ?: factory.createDataSource().also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        smbSource = created
                    }
                }
                (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                    httpSourceFactory != null -> {
                    httpSource ?: httpSourceFactory.createDataSource().also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        httpSource = created
                    }
                }
                isGrowingProvider() &&
                    scheme.equals("file", ignoreCase = true) &&
                    isAppendableProgressiveTsFile(dataSpec.uri.path) -> {
                    growingFileSource ?: GrowingFileDataSource(isGrowingProvider).also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        growingFileSource = created
                    }
                }
                isGrowingProvider() && scheme.equals("content", ignoreCase = true) -> {
                    growingSafSource ?: GrowingSafDataSource(appContext, isGrowingProvider).also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        growingSafSource = created
                    }
                }
                else -> defaultSource
            }
            activeSource = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            activeSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeSource?.responseHeaders ?: emptyMap()

        override fun close() {
            val cur = activeSource
            activeSource = null
            cur?.close()
        }
    }

    companion object {
        private val PROGRESSIVE_CAPTURE_TS_RE = Regex("""^stream(?:-\d+)?\.ts$""", RegexOption.IGNORE_CASE)

        /**
         * Returns true ONLY for appendable progressive capture files (`stream.ts`, `stream-1.ts`, ...),
         * excluding completed HLS segments (`seg-*.ts`, `index-*.ts`) and closed earlier rotation parts
         * so HLS segment playback never stalls waiting for EOF appends.
         */
        internal fun isAppendableProgressiveTsFile(path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            val file = File(path)
            val name = file.name
            if (!PROGRESSIVE_CAPTURE_TS_RE.matches(name)) return false
            val parent = file.parentFile ?: return true
            // Detect failover / TS<->HLS / restart rotation into a newer non-empty session-<k>/ directory.
            val isSessionDir = parent.name.startsWith("session-") && parent.parentFile != null
            val sessionRoot = if (isSessionDir) parent.parentFile!! else parent
            val currentSessionIdx = if (isSessionDir) parent.name.removePrefix("session-").toIntOrNull() ?: 0 else 0
            val hasNewerSession = sessionRoot.listFiles().orEmpty().any { dir ->
                dir.isDirectory && dir.name.startsWith("session-") &&
                    (dir.name.removePrefix("session-").toIntOrNull() ?: 0) > currentSessionIdx &&
                    dir.listFiles()?.isNotEmpty() == true
            }
            if (hasNewerSession) return false
            val siblings = parent.listFiles { f -> f.isFile && PROGRESSIVE_CAPTURE_TS_RE.matches(f.name) }.orEmpty()
            if (siblings.size <= 1) return true
            val latest = siblings.maxByOrNull { partIndexFromName(it.name) } ?: return true
            return latest.name.equals(name, ignoreCase = true)
        }

        private fun partIndexFromName(name: String): Int {
            val base = name.substringBeforeLast('.', name)
            val dash = base.lastIndexOf('-')
            return if (dash >= 0) base.substring(dash + 1).toIntOrNull() ?: 0 else 0
        }
    }
}
