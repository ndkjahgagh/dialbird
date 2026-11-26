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
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.EnumSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class StorageSinkException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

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
    private val FORBIDDEN_PATH_CHARS = Regex("""[:*?"<>|\u0000-\u001F]""")
    private val BLOCKED_HOSTNAMES = setOf(
        "localhost",
        "localhost.localdomain",
        "metadata",
        "metadata.google.internal",
        "169.254.169.254",
        "100.100.100.200",
    )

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
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            // Block AWS IPv6 metadata endpoint fd00:ec2::254
            if (b0 == 0xFD && b1 == 0x00 && b2 == 0x0E && b3 == 0xC2) return false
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
        val resolved = runCatching { InetAddress.getAllByName(normalized) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        if (!resolved.all { isAllowedLanInetAddress(it) }) return null
        val chosen = resolved.firstOrNull { it is Inet4Address } ?: resolved.first()
        return (chosen.hostAddress ?: return null) to parsed.port
    }

    private fun buildSmbClient(encryptData: Boolean): SMBClient {
        val smbConfig = SmbConfig.builder()
            .withTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withSoTimeout(SO_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withEncryptData(encryptData)
            .withDfsEnabled(false)
            .build()
        return SMBClient(smbConfig)
    }

    private fun isNonEncryptionFailure(error: Throwable): Boolean {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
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
     * Connects to the verified LAN SMB server preferring SMB3 transport encryption.
     * If a LAN NAS rejects SMB3 encryption (e.g. SMB 2.0/2.1-only share), retries once
     * without transport encryption strictly on the already-verified private LAN IP.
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
                connection = client.connect(verifiedIp, port)
                val auth = if (config.username.isBlank()) {
                    AuthenticationContext.guest()
                } else {
                    AuthenticationContext(
                        config.username.trim(),
                        config.password.toCharArray(),
                        config.domain.trim(),
                    )
                }
                session = connection.authenticate(auth)
                val connected = session.connectShare(cleanShare)
                share = connected as? DiskShare
                    ?: throw IOException("SMB target is not a disk share")
                return SmbSessionHandle(client, connection, session, share, encryptData)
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
            if (isNonEncryptionFailure(encryptedErr)) {
                throw encryptedErr
            }
            // Fallback to unencrypted LAN SMB2 when NAS does not support SMB3 encryption.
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

    private fun sanitizeFileName(raw: String): String {
        val safe = raw.trim()
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]+"""), "_")
            .replace("..", "_")
            .trim('_', ' ', '.')
            .take(120)
            .ifBlank { "recording_${System.currentTimeMillis()}" }
        return if (safe.endsWith(".ts", ignoreCase = true)) safe else "$safe.ts"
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
            val code = classifyTestErrorCode(e)
            SmbTestResult(
                ok = false,
                detail = safeUserErrorMessage(code),
                errorCode = code,
            )
        }
    }

    private fun classifyTestErrorCode(error: Throwable): String {
        val chain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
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
        else -> "Could not connect to SMB/NAS share."
    }

    fun openRecordingOutputStream(config: SmbDvrConfig, fileName: String): SmbWriteHandle? {
        if (!config.isConfigured || !isAllowedLanSmbHost(config.host)) return null
        val cleanShare = sanitizeShareName(config.share) ?: return null
        val cleanSubdir = sanitizeSubdir(config.subdir) ?: return null
        val safeName = sanitizeFileName(fileName)
        val relativePath = if (cleanSubdir.isEmpty()) safeName else "$cleanSubdir\\$safeName"

        var sessionHandle: SmbSessionHandle? = null
        var smbFile: SmbFile? = null
        return try {
            sessionHandle = connectAndAuthenticate(config.copy(share = cleanShare, subdir = cleanSubdir))
            ensureDirectoryPath(sessionHandle.share, cleanSubdir)
            smbFile = sessionHandle.share.openFile(
                relativePath,
                EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ, AccessMask.DELETE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            )
            val rawOut = smbFile.outputStream
            val capturedFile = smbFile
            val capturedSession = sessionHandle
            val closedFlag = AtomicBoolean(false)
            val releaseAll = {
                if (closedFlag.compareAndSet(false, true)) {
                    runCatching { rawOut.close() }
                    runCatching { capturedFile.close() }
                    runCatching { capturedSession.close() }
                }
            }
            val guardedOut = object : OutputStream() {
                override fun write(b: Int) {
                    try {
                        rawOut.write(b)
                    } catch (e: Exception) {
                        throw StorageSinkException("SMB recording write failed", e)
                    }
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    try {
                        rawOut.write(b, off, len)
                    } catch (e: Exception) {
                        throw StorageSinkException("SMB recording write failed", e)
                    }
                }

                override fun flush() {
                    try {
                        rawOut.flush()
                    } catch (e: Exception) {
                        throw StorageSinkException("SMB recording flush failed", e)
                    }
                }

                override fun close() {
                    releaseAll()
                }
            }
            SmbWriteHandle(
                outputStream = guardedOut,
                relativePath = relativePath,
                closeAction = releaseAll,
            )
        } catch (_: Exception) {
            runCatching { smbFile?.close() }
            runCatching { sessionHandle?.close() }
            null
        }
    }

    fun deleteRecording(config: SmbDvrConfig, relativePath: String): Boolean {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) return false
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return false
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                if (handle.share.fileExists(cleanPath)) {
                    handle.share.rm(cleanPath)
                    true
                } else {
                    false
                }
            }
        }.getOrDefault(false)
    }

    fun recordingByteSize(config: SmbDvrConfig, relativePath: String): Long? {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) return null
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return null
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                if (!handle.share.fileExists(cleanPath)) return@use null
                handle.share.getFileInformation(cleanPath).standardInformation.endOfFile
            }
        }.getOrNull()
    }

    fun readTextFile(config: SmbDvrConfig, relativePath: String, maxBytes: Int = 2 * 1024 * 1024): String? {
        if (config.host.isBlank() || config.share.isBlank() || !isAllowedLanSmbHost(config.host)) return null
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return null
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                if (!handle.share.fileExists(cleanPath)) return@use null
                handle.share.openFile(
                    cleanPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                ).use { file ->
                    val len = file.fileInformation.standardInformation.endOfFile
                    if (len <= 0L || len > maxBytes.toLong()) return@use null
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
                    String(out.toByteArray(), Charsets.UTF_8)
                }
            }
        }.getOrNull()
    }

    fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
        if (!config.isConfigured || !isAllowedLanSmbHost(config.host)) return false
        val cleanPath = sanitizeRelativeFilePath(relativePath) ?: return false
        val parentDir = cleanPath.substringBeforeLast('\\', "")
        val tmpPath = "$cleanPath.tmp"
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > 2 * 1024 * 1024) return false
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                ensureDirectoryPath(handle.share, parentDir)
                handle.share.openFile(
                    tmpPath,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
                    SMB2CreateDisposition.FILE_OVERWRITE_IF,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                ).use { tmpFile ->
                    tmpFile.outputStream.use { os ->
                        os.write(bytes)
                        os.flush()
                    }
                    tmpFile.rename(cleanPath, true)
                }
                true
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
) : BaseDataSource(/* isNetwork = */ true) {

    constructor(config: SmbDvrConfig, relativePath: String) : this({ config }, relativePath)

    private var currentUri: Uri? = null
    private var readHandle: SmbRecordingStorage.ReadHandle? = null
    private var currentOffset: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        val targetPath = relativePath?.takeIf { it.isNotBlank() }
            ?: SmbRecordingStorage.parseSmbRelativePath(dataSpec.uri)
            ?: throw IOException("Missing SMB recording path")
        val handle = SmbRecordingStorage.openReadSession(configProvider(), targetPath)
        val fileLen = handle.fileLength
        if (dataSpec.position < 0L || (fileLen >= 0L && dataSpec.position > fileLen)) {
            handle.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        readHandle = handle
        currentOffset = dataSpec.position
        bytesRemaining = when {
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
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val handle = readHandle ?: throw IOException("SMB data source is not open")
        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        val bytesRead = try {
            handle.file.read(buffer, currentOffset, offset, toRead)
        } catch (e: SMBApiException) {
            if (e.status == NtStatus.STATUS_END_OF_FILE) {
                return C.RESULT_END_OF_INPUT
            }
            throw IOException("SMB read error", e)
        } catch (e: Exception) {
            if (e is IOException) throw e
            throw IOException("SMB read error", e)
        }
        if (bytesRead <= 0) {
            return C.RESULT_END_OF_INPUT
        }
        currentOffset += bytesRead.toLong()
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = (bytesRemaining - bytesRead.toLong()).coerceAtLeast(0L)
        }
        bytesTransferred(bytesRead)
        return bytesRead
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        val handle = readHandle
        readHandle = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

@UnstableApi
class SmbDataSourceFactory(
    private val configProvider: () -> SmbDvrConfig,
    private val relativePath: String? = null,
) : DataSource.Factory {
    constructor(config: SmbDvrConfig, relativePath: String? = null) : this({ config }, relativePath)

    override fun createDataSource(): DataSource = SmbMedia3DataSource(configProvider, relativePath)
}

/**
 * Routes `smb://` URIs to [smbDataSourceFactory] and all other URIs (`file://`, `content://`,
 * `http(s)://`) to Media3's [DefaultDataSource] so [SavedPlayer] seamlessly plays local, SAF, and
 * NAS-stored recordings with full seeking and playback speed support.
 */
@UnstableApi
class SavedRecordingDataSourceFactory(
    private val context: Context,
    private val smbDataSourceFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(
        defaultSource = DefaultDataSource.Factory(context.applicationContext).createDataSource(),
        smbSourceFactory = smbDataSourceFactory,
    )

    private class RoutingDataSource(
        private val defaultSource: DataSource,
        private val smbSourceFactory: DataSource.Factory,
    ) : DataSource {
        private val transferListeners = mutableListOf<TransferListener>()
        private var smbSource: DataSource? = null
        private var activeSource: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            defaultSource.addTransferListener(transferListener)
            smbSource?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target = if (dataSpec.uri.scheme.equals(SmbRecordingStorage.SMB_URI_SCHEME, ignoreCase = true)) {
                smbSource ?: smbSourceFactory.createDataSource().also { created ->
                    transferListeners.forEach(created::addTransferListener)
                    smbSource = created
                }
            } else {
                defaultSource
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
}
