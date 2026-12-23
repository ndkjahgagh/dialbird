package com.dialbird.app.recording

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
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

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

private class JvmSmbIndexSession(
    private val share: DiskShare,
) : SmbIndexSession {
    override fun readTextFileResult(cleanPath: String, maxBytes: Int): SmbTextReadResult =
        SmbRecordingStorage.readTextFileResult(share, cleanPath, maxBytes)

    override fun writeTextFileAtomic(cleanPath: String, content: String): Boolean =
        SmbRecordingStorage.writeTextFileAtomic(share, cleanPath, content)
}

internal actual fun platformResolveSmbHostBytes(host: String): List<ByteArray>? =
    runCatching { InetAddress.getAllByName(host)?.map { it.address } }.getOrNull()

internal actual fun defaultSmbPlatformTransport(): SmbPlatformTransport = object : SmbPlatformTransport {
    private val shareLocks = ConcurrentHashMap<String, JvmShareLockEntry>()

    override fun testConnection(config: SmbDvrConfig): SmbTestResult =
        SmbRecordingStorage.testConnectionJvm(config)

    override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult =
        SmbRecordingStorage.deleteRecordingResultJvm(config, relativePath)

    override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult =
        SmbRecordingStorage.recordingSizeResultJvm(config, relativePath)

    override fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult =
        SmbRecordingStorage.readTextFileResultJvm(config, relativePath, maxBytes)

    override fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean =
        SmbRecordingStorage.writeTextFileAtomicJvm(config, relativePath, content)

    override fun withExclusiveIndexLockSession(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int,
        block: (SmbIndexSession) -> Boolean,
    ): Boolean = SmbRecordingStorage.withExclusiveIndexLock(config, lockRelativePath, maxAttempts) { share ->
        block(JvmSmbIndexSession(share))
    } ?: false

    override fun <T> withProcessShareLock(
        lockKey: String,
        fallback: (() -> T) -> T,
        block: () -> T,
    ): T {
        val entry = shareLocks.compute(lockKey) { _, cur ->
            (cur ?: JvmShareLockEntry()).also { it.refs.incrementAndGet() }
        }!!
        entry.lock.lock()
        return try {
            block()
        } finally {
            entry.lock.unlock()
            if (entry.refs.decrementAndGet() <= 0 && shareLocks.size > 16) {
                shareLocks.computeIfPresent(lockKey) { _, cur ->
                    if (cur === entry && cur.refs.get() <= 0) null else cur
                }
            }
        }
    }
}

private class JvmShareLockEntry {
    val lock = ReentrantLock()
    val refs = AtomicInteger(0)
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SmbRecordingStorageBase actual constructor() {
    companion object {
        private const val CONNECT_TIMEOUT_SEC = 10L
        private const val SO_TIMEOUT_SEC = 15L
        private const val MAX_WRITE_RECONNECTS = 3
        private const val SMB_RECONNECT_WINDOW_MS = 45_000L
        private const val SMB_STAGE_BUFFER_BYTES = 64 * 1024
        private const val HEALTHY_BYTES_TO_RESET_RECONNECT = 1024L * 1024L

        // After an abrupt network loss the NAS can keep the previous handle open for minutes. A reconnect
        // must be allowed next to it, so never request an access right that the share mode does not grant.
        internal val RECORDING_SINK_ACCESS: Set<AccessMask> =
            EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.GENERIC_READ)
        internal val RECORDING_SINK_SHARE: Set<SMB2ShareAccess> =
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE)
        private val HOSTNAME_RE =
            Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")
    }

    data class SmbSessionHandle(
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

    class ReadHandle(
        private val sessionHandle: SmbSessionHandle,
        val file: SmbFile,
        val fileLength: Long,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        fun read(offset: Long, buffer: ByteArray, bufferOffset: Int = 0, length: Int = buffer.size - bufferOffset): Int =
            file.read(buffer, offset, bufferOffset, length)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { file.close() }
            runCatching { sessionHandle.close() }
        }
    }

    fun isAllowedLanInetAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        return SmbRecordingStorage.isAllowedLanAddressBytes(addr.address)
    }

    fun isAllowedLanSmbHost(
        host: String,
        resolver: (String) -> Array<InetAddress>?,
    ): Boolean = SmbRecordingStorage.isAllowedLanSmbHostWithResolver(host) { h ->
        resolver(h)?.map { it.address }
    }

    private fun resolveVerifiedLanTarget(rawHost: String): Pair<String, Int>? {
        val parsed = SmbRecordingStorage.parseHostAndPort(rawHost) ?: return null
        val normalized = parsed.host
        if (normalized in SmbRecordingStorage.BLOCKED_HOSTNAMES) return null

        com.dialbird.app.data.net.DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return null
            if (!isAllowedLanInetAddress(addr)) return null
            return (addr.hostAddress ?: return null) to parsed.port
        }
        if (':' in normalized) {
            val bytes = com.dialbird.app.data.net.DialbirdIpUtils.parseIpv6Literal(normalized) ?: return null
            val addr = runCatching { InetAddress.getByAddress(bytes) }.getOrNull() ?: return null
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

    internal class SmbNegotiatedWithoutEncryptionException(
        message: String,
    ) : SmbEncryptionRequiredException(message)

    @JvmOverloads
    fun buildSmbConfig(
        encryptData: Boolean,
        signingRequired: Boolean = false,
    ): SmbConfig = buildSmbConfigInternal(
        encryptData = encryptData,
        signingRequired = signingRequired,
        restrictToSmb3 = encryptData,
    )

    private fun buildSmbConfigInternal(
        encryptData: Boolean,
        signingRequired: Boolean,
        restrictToSmb3: Boolean,
    ): SmbConfig {
        val builder = SmbConfig.builder()
            .withTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withSoTimeout(SO_TIMEOUT_SEC, TimeUnit.SECONDS)
            .withEncryptData(encryptData)
            .withSigningRequired(signingRequired)
            .withDfsEnabled(false)
        if (restrictToSmb3) {
            builder.withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
        }
        return builder.build()
    }

    internal fun buildSmb2FallbackConfig(authenticated: Boolean): SmbConfig =
        buildSmbConfig(encryptData = false, signingRequired = authenticated)

    internal fun shouldAllowSmb2Fallback(error: Throwable, allowFallback: Boolean): Boolean =
        allowFallback && error is SmbNegotiatedWithoutEncryptionException

    private fun buildSmbClient(
        encryptData: Boolean,
        signingRequired: Boolean = false,
        restrictToSmb3: Boolean = encryptData,
    ): SMBClient = SMBClient(buildSmbConfigInternal(encryptData, signingRequired, restrictToSmb3))

    fun isNonEncryptionFailure(error: Throwable): Boolean {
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
                    code == 0xC000006AL ||
                    code == 0xC0000234L
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun connectAndAuthenticate(config: SmbDvrConfig): SmbSessionHandle {
        val cleanShare = SmbRecordingStorage.sanitizeShareName(config.share)
            ?: throw IOException("Invalid SMB share name")
        val target = resolveVerifiedLanTarget(config.host)
            ?: throw IOException("SMB host is not a reachable private LAN address")
        val (verifiedIp, port) = target

        fun openWithEncryption(
            encryptData: Boolean,
            signingRequired: Boolean,
            restrictToSmb3: Boolean,
        ): SmbSessionHandle {
            val client = buildSmbClient(
                encryptData = encryptData,
                signingRequired = signingRequired,
                restrictToSmb3 = restrictToSmb3,
            )
            var connection: Connection? = null
            var session: Session? = null
            var share: DiskShare? = null
            var passwordChars: CharArray? = null
            try {
                connection = client.connect(verifiedIp, port)
                val dialect = connection.negotiatedProtocol.dialect
                val connSupportsEnc = connection.connectionContext.supportsEncryption()
                if (encryptData && (!dialect.isSmb3x || !connSupportsEnc)) {
                    throw SmbNegotiatedWithoutEncryptionException(
                        "SMB server negotiated $dialect without SMB3 encryption capability",
                    )
                }
                val auth = if (config.username.isBlank()) {
                    AuthenticationContext.guest()
                } else {
                    val chars = config.password.toCharArray()
                    passwordChars = chars
                    AuthenticationContext(
                        config.username.trim(),
                        chars,
                        config.domain.trim(),
                    )
                }
                session = try {
                    connection.authenticate(auth)
                } finally {
                    passwordChars?.fill('\u0000')
                    passwordChars = null
                }
                val actuallyEncrypted = dialect.isSmb3x && connSupportsEnc && session.shouldEncryptData()
                if (encryptData && !actuallyEncrypted) {
                    // A requested guest session has no encryption keys. The existing opt-in
                    // fallback may retry guest access, but never downgrade a named account.
                    if (config.username.isBlank()) {
                        throw SmbNegotiatedWithoutEncryptionException("Guest session has no SMB encryption keys")
                    }
                    throw SmbEncryptionRequiredException(
                        "SMB session did not negotiate transport encryption",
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
            } finally {
                passwordChars?.fill('\u0000')
            }
        }

        return try {
            openWithEncryption(
                encryptData = true,
                signingRequired = false,
                restrictToSmb3 = !config.allowUnencryptedSmb2Fallback,
            )
        } catch (encryptedErr: Exception) {
            if (!shouldAllowSmb2Fallback(encryptedErr, config.allowUnencryptedSmb2Fallback)) {
                throw encryptedErr
            }
            val authenticated = config.username.isNotBlank()
            try {
                openWithEncryption(
                    encryptData = false,
                    signingRequired = authenticated,
                    restrictToSmb3 = false,
                )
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
                try {
                    share.mkdir(cur)
                } catch (e: SMBApiException) {
                    if (e.status != NtStatus.STATUS_OBJECT_NAME_COLLISION || !share.folderExists(cur)) {
                        throw e
                    }
                }
            }
        }
    }

    internal fun testConnectionJvm(config: SmbDvrConfig): SmbTestResult {
        if (config.host.isBlank() || config.share.isBlank()) {
            return SmbTestResult(ok = false, detail = "Enter a LAN host and share name.", errorCode = "MISSING_FIELDS")
        }
        if (!SmbRecordingStorage.isAllowedLanSmbHost(config.host)) {
            return SmbTestResult(
                ok = false,
                detail = "Only private LAN IP addresses or local hostnames are allowed for SMB/NAS.",
                errorCode = "NON_LAN_HOST",
            )
        }
        val cleanShare = SmbRecordingStorage.sanitizeShareName(config.share)
            ?: return SmbTestResult(ok = false, detail = "Invalid share name.", errorCode = "INVALID_SHARE")
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(config.subdir)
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

    fun classifyTestErrorCode(error: Throwable): String {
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

    @Deprecated(
        message = "allowFallback is unused; call classifyTestErrorCode(error)",
        replaceWith = ReplaceWith("classifyTestErrorCode(error)"),
    )
    fun classifyTestErrorCode(error: Throwable, @Suppress("UNUSED_PARAMETER") allowFallback: Boolean): String =
        classifyTestErrorCode(error)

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

    fun openRecordingOutputStream(config: SmbDvrConfig, fileName: String): SmbWriteHandle? {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return null
        val cleanShare = SmbRecordingStorage.sanitizeShareName(config.share) ?: return null
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(config.subdir) ?: return null
        val safeName = SmbRecordingStorage.sanitizeFileName(fileName)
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
                val disposition = if (reopen) {
                    SMB2CreateDisposition.FILE_OPEN
                } else {
                    SMB2CreateDisposition.FILE_OVERWRITE_IF
                }
                smbFile = sessionHandle.share.openFile(
                    relativePath,
                    RECORDING_SINK_ACCESS,
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    RECORDING_SINK_SHARE,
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
        val writeLock = ReentrantLock()
        val ioLock = Any()
        var currentSink: ActiveSmbSink? = initialSink
        val stageBuf = ByteArray(SMB_STAGE_BUFFER_BYTES)
        var stageLen = 0
        var reconnectCount = 0
        var healthyBytesSinceReconnect = 0L
        var sinkPoisoned = false
        val closedFlag = AtomicBoolean(false)

        fun recordHealthyWriteBytes(bytesWritten: Long) {
            if (reconnectCount <= 0 || bytesWritten <= 0L) return
            healthyBytesSinceReconnect += bytesWritten
            if (healthyBytesSinceReconnect >= HEALTHY_BYTES_TO_RESET_RECONNECT) {
                reconnectCount = 0
                healthyBytesSinceReconnect = 0L
            }
        }

        val releaseAll = {
            if (closedFlag.compareAndSet(false, true)) {
                val sinkToClose = synchronized(ioLock) {
                    val s = currentSink
                    currentSink = null
                    s
                }
                sinkToClose?.closeQuietly()
            }
        }

        fun sleepReconnectBackoff(delayMs: Long) {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
            while (!closedFlag.get()) {
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remMs <= 0L) break
                try {
                    Thread.sleep(minOf(50L, remMs))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw StorageSinkException("SMB reconnect interrupted")
                }
            }
        }

        fun writePositionalWithReconnect(
            src: ByteArray,
            srcOffset: Int,
            length: Int,
            onCommitted: ((Int) -> Unit)? = null,
        ) {
            var curOff = srcOffset
            var remaining = length
            while (remaining > 0) {
                if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                val sink = synchronized(ioLock) {
                    if (closedFlag.get()) null else currentSink
                } ?: throw StorageSinkException("SMB recording handle unavailable")
                val chunkLen = minOf(remaining, SMB_STAGE_BUFFER_BYTES)
                try {
                    val nLong = sink.file.write(src, committedOffset, curOff, chunkLen)
                    if (nLong <= 0L) throw IOException("SMB positional write returned $nLong bytes")
                    val n = nLong.toInt()
                    committedOffset += nLong
                    curOff += n
                    remaining -= n
                    onCommitted?.invoke(n)
                    recordHealthyWriteBytes(nLong)
                } catch (firstErr: Exception) {
                    if (closedFlag.get() || reconnectCount >= MAX_WRITE_RECONNECTS) {
                        sinkPoisoned = true
                        throw StorageSinkException("SMB recording write failed", firstErr)
                    }
                    // Detach and close the broken sink outside ioLock, then sleep and reopen outside ioLock
                    // so close() never blocks waiting on reconnect backoff or network handshakes.
                    val detached = synchronized(ioLock) {
                        val s = if (currentSink === sink) {
                            currentSink = null
                            sink
                        } else {
                            null
                        }
                        s
                    }
                    detached?.closeQuietly()
                    reconnectCount++
                    healthyBytesSinceReconnect = 0L
                    // M188: Retry openSink(reopen = true) with growing backoff across a 45 s window so
                    // transient NAS/Wi-Fi drops do not immediately abandon SMB for internal storage.
                    val reconnectDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SMB_RECONNECT_WINDOW_MS)
                    var attemptDelayMs = 500L
                    var lastReErr: Exception? = null
                    var reconnected: ActiveSmbSink? = null
                    while (!closedFlag.get()) {
                        try {
                            sleepReconnectBackoff(attemptDelayMs)
                        } catch (e: StorageSinkException) {
                            sinkPoisoned = true
                            e.addSuppressed(firstErr)
                            throw e
                        }
                        if (closedFlag.get()) {
                            sinkPoisoned = true
                            throw StorageSinkException("SMB recording handle closed during reconnect", firstErr)
                        }
                        try {
                            reconnected = openSink(reopen = true)
                            break
                        } catch (reErr: StorageSinkException) {
                            // Non-retryable truncation or integrity error on the NAS file.
                            sinkPoisoned = true
                            reErr.addSuppressed(firstErr)
                            throw reErr
                        } catch (reErr: Exception) {
                            lastReErr = reErr
                            if (System.nanoTime() >= reconnectDeadlineNs) break
                            attemptDelayMs = minOf(attemptDelayMs * 2L, 5_000L)
                        }
                    }
                    if (reconnected == null) {
                        sinkPoisoned = true
                        val err = StorageSinkException("SMB reconnect failed", lastReErr ?: firstErr)
                        if (lastReErr != null) err.addSuppressed(firstErr)
                        throw err
                    }
                    val installed = synchronized(ioLock) {
                        if (closedFlag.get()) {
                            false
                        } else {
                            currentSink = reconnected
                            true
                        }
                    }
                    if (!installed) {
                        reconnected.closeQuietly()
                        sinkPoisoned = true
                        throw StorageSinkException("SMB recording handle closed during reconnect", firstErr)
                    }
                    try {
                        val nLong = reconnected.file.write(src, committedOffset, curOff, chunkLen)
                        if (nLong <= 0L) throw IOException("SMB positional write after reconnect returned $nLong bytes")
                        val n = nLong.toInt()
                        committedOffset += nLong
                        curOff += n
                        remaining -= n
                        onCommitted?.invoke(n)
                        recordHealthyWriteBytes(nLong)
                    } catch (retryErr: Exception) {
                        sinkPoisoned = true
                        retryErr.addSuppressed(firstErr)
                        throw StorageSinkException("SMB write failed after reconnect", retryErr)
                    }
                }
            }
        }

        fun flushStageLocked() {
            if (stageLen <= 0 || sinkPoisoned) return
            val count = stageLen
            var flushed = 0
            try {
                writePositionalWithReconnect(stageBuf, 0, count) { n ->
                    flushed += n
                }
            } catch (e: Throwable) {
                sinkPoisoned = true
                throw e
            } finally {
                if (flushed > 0) {
                    val remaining = (count - flushed).coerceAtLeast(0)
                    if (remaining > 0) {
                        System.arraycopy(stageBuf, flushed, stageBuf, 0, remaining)
                    }
                    stageLen = remaining
                }
            }
        }

        val guardedOut = object : OutputStream() {
            override fun write(b: Int) {
                writeLock.lock()
                try {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    if (sinkPoisoned) throw StorageSinkException("SMB recording sink previously failed")
                    if (stageLen >= stageBuf.size) flushStageLocked()
                    stageBuf[stageLen++] = b.toByte()
                } finally {
                    writeLock.unlock()
                }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
                if (len == 0) return
                writeLock.lock()
                try {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    if (sinkPoisoned) throw StorageSinkException("SMB recording sink previously failed")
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
                        writePositionalWithReconnect(b, curOff, directLen)
                        curOff += directLen
                        remaining -= directLen
                    }
                    if (remaining > 0) {
                        System.arraycopy(b, curOff, stageBuf, stageLen, remaining)
                        stageLen += remaining
                    }
                } finally {
                    writeLock.unlock()
                }
            }

            override fun flush() {
                writeLock.lock()
                try {
                    if (closedFlag.get()) throw StorageSinkException("SMB recording handle is closed")
                    if (sinkPoisoned) throw StorageSinkException("SMB recording sink previously failed")
                    flushStageLocked()
                } finally {
                    writeLock.unlock()
                }
            }

            override fun close() {
                if (!closedFlag.get() && writeLock.tryLock()) {
                    try {
                        if (!closedFlag.get() && !sinkPoisoned) {
                            runCatching { flushStageLocked() }
                        }
                    } finally {
                        writeLock.unlock()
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

    internal fun deleteRecordingResultJvm(config: SmbDvrConfig, relativePath: String): SmbDeleteResult {
        if (config.host.isBlank() || config.share.isBlank() || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) {
            return SmbDeleteResult.Failed("INVALID_CONFIG")
        }
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath)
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
            else SmbDeleteResult.Failed(classifyTestErrorCode(e))
        }
    }

    internal fun recordingSizeResultJvm(config: SmbDvrConfig, relativePath: String): SmbSizeResult {
        if (config.host.isBlank() || config.share.isBlank() || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) {
            return SmbSizeResult.Unreachable
        }
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return SmbSizeResult.NotFound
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

    fun readTextFileResult(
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
                if (offset < len) return SmbTextReadResult.ReadError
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

    internal fun readTextFileResultJvm(
        config: SmbDvrConfig,
        relativePath: String,
        maxBytes: Int = 2 * 1024 * 1024,
    ): SmbTextReadResult {
        if (config.host.isBlank() || config.share.isBlank() || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) {
            return SmbTextReadResult.ReadError
        }
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return SmbTextReadResult.NotFound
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

    fun <T> withExclusiveIndexLock(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int = 8,
        block: (DiskShare) -> T,
    ): T? {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return null
        val cleanLock = SmbRecordingStorage.sanitizeRelativeFilePath(lockRelativePath) ?: return null
        val parentDir = cleanLock.substringBeforeLast('\\', "")
        val handle = try {
            connectAndAuthenticate(config)
        } catch (_: Exception) {
            return null
        }
        return handle.use { activeHandle ->
            var lockFile: SmbFile? = null
            try {
                try {
                    ensureDirectoryPath(activeHandle.share, parentDir)
                    for (attempt in 0 until maxAttempts) {
                        try {
                            lockFile = activeHandle.share.openFile(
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
                } catch (_: Exception) {
                    return@use null
                }
                if (lockFile == null) return@use null
                block(activeHandle.share)
            } finally {
                runCatching { lockFile?.close() }
            }
        }
    }

    fun writeTextFileAtomic(share: DiskShare, cleanPath: String, content: String): Boolean {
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

    internal fun writeTextFileAtomicJvm(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
        if (!config.isConfigured || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) return false
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return false
        return runCatching {
            connectAndAuthenticate(config).use { handle ->
                writeTextFileAtomic(handle.share, cleanPath, content)
            }
        }.getOrDefault(false)
    }

    fun openReadSession(config: SmbDvrConfig, relativePath: String): ReadHandle {
        if (config.host.isBlank() || config.share.isBlank() || !SmbRecordingStorage.isAllowedLanSmbHost(config.host)) {
            throw IOException("SMB storage is not configured on a valid LAN host")
        }
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath)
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
}
