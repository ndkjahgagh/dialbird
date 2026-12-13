package com.dialbird.app.recording

import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.memcpy
import platform.posix.size_t
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6
import kotlin.concurrent.Volatile

interface AppleSmbDelegate {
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
}

object AppleSmbBridge {
    @Volatile
    var delegate: AppleSmbDelegate? = null

    fun register(delegate: AppleSmbDelegate) {
        this.delegate = delegate
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class SmbRecordingStorageBase actual constructor()

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformResolveSmbHostBytes(host: String): List<ByteArray>? = memScoped {
    val hints = alloc<addrinfo>().apply {
        ai_family = AF_UNSPEC
        ai_socktype = SOCK_STREAM
    }
    val resultPtr = alloc<CPointerVar<addrinfo>>()
    val rc = getaddrinfo(host, null, hints.ptr, resultPtr.ptr)
    try {
        if (rc != 0 || resultPtr.value == null) return@memScoped null
        val out = ArrayList<ByteArray>(4)
        var cur = resultPtr.value
        while (cur != null) {
            val info = cur.pointed
            val sa = info.ai_addr
            if (sa != null) {
                when (info.ai_family) {
                    AF_INET -> {
                        val sin = sa.reinterpret<sockaddr_in>().pointed
                        val bytes = ByteArray(4)
                        bytes.usePinned { pinned ->
                            memcpy(pinned.addressOf(0), sin.sin_addr.ptr, 4.convert<size_t>())
                        }
                        out.add(bytes)
                    }
                    AF_INET6 -> {
                        val sin6 = sa.reinterpret<sockaddr_in6>().pointed
                        val bytes = ByteArray(16)
                        bytes.usePinned { pinned ->
                            memcpy(pinned.addressOf(0), sin6.sin6_addr.ptr, 16.convert<size_t>())
                        }
                        out.add(bytes)
                    }
                }
            }
            cur = info.ai_next
        }
        out.takeIf { it.isNotEmpty() }
    } finally {
        resultPtr.value?.let { freeaddrinfo(it) }
    }
}

internal actual fun defaultSmbPlatformTransport(): SmbPlatformTransport = object : SmbPlatformTransport {
    private fun resolveAndSanitizeConfig(
        config: SmbDvrConfig,
        requireConfigured: Boolean,
    ): SmbDvrConfig? {
        if (requireConfigured && !config.isConfigured) return null
        val cleanHost = config.host.trim()
        if (cleanHost.isBlank() || config.share.isBlank()) return null
        val pinnedHost = when (
            val resolved = SmbRecordingStorage.resolveAndPinLanHostWithResolver(
                cleanHost,
                ::platformResolveSmbHostBytes,
            )
        ) {
            is SmbRecordingStorage.PinnedLanHostResult.Pinned -> resolved.hostAndPort
            SmbRecordingStorage.PinnedLanHostResult.NonLanHost,
            SmbRecordingStorage.PinnedLanHostResult.Unresolved,
            -> return null
        }
        val cleanShare = SmbRecordingStorage.sanitizeShareName(config.share) ?: return null
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(config.subdir) ?: return null
        return config.copy(
            host = pinnedHost,
            share = cleanShare,
            subdir = cleanSubdir,
        )
    }

    override fun testConnection(config: SmbDvrConfig): SmbTestResult {
        val cleanHost = config.host.trim()
        if (cleanHost.isBlank() || config.share.isBlank()) {
            return SmbTestResult(ok = false, detail = "Enter a LAN host and share name.", errorCode = "MISSING_FIELDS")
        }
        val cleanShare = SmbRecordingStorage.sanitizeShareName(config.share)
            ?: return SmbTestResult(ok = false, detail = "Invalid share name.", errorCode = "INVALID_SHARE")
        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(config.subdir)
            ?: return SmbTestResult(ok = false, detail = "Invalid subfolder path.", errorCode = "INVALID_SUBDIR")
        val pinnedHost = when (
            val resolved = SmbRecordingStorage.resolveAndPinLanHostWithResolver(
                cleanHost,
                ::platformResolveSmbHostBytes,
            )
        ) {
            is SmbRecordingStorage.PinnedLanHostResult.Pinned -> resolved.hostAndPort
            SmbRecordingStorage.PinnedLanHostResult.Unresolved -> return SmbTestResult(
                ok = false,
                detail = "Could not resolve LAN host name.",
                errorCode = "HOST_UNRESOLVED",
            )
            SmbRecordingStorage.PinnedLanHostResult.NonLanHost -> return SmbTestResult(
                ok = false,
                detail = "Only private LAN IP addresses or local hostnames are allowed for SMB/NAS.",
                errorCode = "NON_LAN_HOST",
            )
        }
        val safeConfig = config.copy(host = pinnedHost, share = cleanShare, subdir = cleanSubdir)
        return AppleSmbBridge.delegate?.testConnection(safeConfig)
            ?: SmbTestResult(ok = false, detail = "SMB/NAS transport is not initialized.", errorCode = "UNSUPPORTED")
    }

    override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult {
        val safeConfig = resolveAndSanitizeConfig(config, requireConfigured = false)
            ?: return SmbDeleteResult.Failed("INVALID_CONFIG")
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath)
            ?: return SmbDeleteResult.Failed("INVALID_PATH")
        return AppleSmbBridge.delegate?.deleteRecordingResult(safeConfig, cleanPath)
            ?: SmbDeleteResult.Failed("UNSUPPORTED")
    }

    override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult {
        val safeConfig = resolveAndSanitizeConfig(config, requireConfigured = false)
            ?: return SmbSizeResult.Unreachable
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath)
            ?: return SmbSizeResult.NotFound
        return AppleSmbBridge.delegate?.recordingSizeResult(safeConfig, cleanPath)
            ?: SmbSizeResult.Unreachable
    }

    private val maxAtomicTextBytes: Int
        get() = 2 * 1024 * 1024

    override fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult {
        val safeConfig = resolveAndSanitizeConfig(config, requireConfigured = false)
            ?: return SmbTextReadResult.ReadError
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath)
            ?: return SmbTextReadResult.NotFound
        if (maxBytes <= 0) return SmbTextReadResult.ReadError
        val boundedMaxBytes = minOf(maxBytes, maxAtomicTextBytes)
        return AppleSmbBridge.delegate?.readTextFileResult(safeConfig, cleanPath, boundedMaxBytes)
            ?: SmbTextReadResult.ReadError
    }

    override fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
        val safeConfig = resolveAndSanitizeConfig(config, requireConfigured = true) ?: return false
        val cleanPath = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return false
        if (content.encodeToByteArray().size > maxAtomicTextBytes) return false
        return AppleSmbBridge.delegate?.writeTextFileAtomic(safeConfig, cleanPath, content) ?: false
    }

    override fun withExclusiveIndexLockSession(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int,
        block: (SmbIndexSession) -> Boolean,
    ): Boolean {
        val safeConfig = resolveAndSanitizeConfig(config, requireConfigured = true) ?: return false
        val cleanLock = SmbRecordingStorage.sanitizeRelativeFilePath(lockRelativePath) ?: return false
        return AppleSmbBridge.delegate?.withExclusiveIndexLockSession(safeConfig, cleanLock, maxAttempts) { rawSession ->
            val boundedSession = object : SmbIndexSession {
                override fun readTextFileResult(cleanPath: String, maxBytes: Int): SmbTextReadResult {
                    if (maxBytes <= 0) return SmbTextReadResult.ReadError
                    val clean = SmbRecordingStorage.sanitizeRelativeFilePath(cleanPath)
                        ?: return SmbTextReadResult.NotFound
                    return rawSession.readTextFileResult(clean, minOf(maxBytes, maxAtomicTextBytes))
                }

                override fun writeTextFileAtomic(cleanPath: String, content: String): Boolean {
                    val clean = SmbRecordingStorage.sanitizeRelativeFilePath(cleanPath) ?: return false
                    if (content.encodeToByteArray().size > maxAtomicTextBytes) return false
                    return rawSession.writeTextFileAtomic(clean, content)
                }
            }
            block(boundedSession)
        } ?: false
    }
}
