package com.dialbird.app.data.windows

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared Windows DPAPI + cross-process advisory file-lock + atomic file replacement utilities
 * so `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe` can share config, secrets, and TLS
 * material under `LocalState\Dialbird\` without races or partial writes.
 */
internal object WindowsDpapi {
    private val localProcessLocks = ConcurrentHashMap<String, Any>()
    private val caseInsensitiveFs: Boolean by lazy { Platform.isWindows() || Platform.isMac() }
    private val supportsPosix: Boolean by lazy {
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    }
    private val posixOwnerOnlyPerms by lazy {
        PosixFilePermissions.fromString("rw-------")
    }
    private val posixOwnerOnlyAttr by lazy {
        PosixFilePermissions.asFileAttribute(posixOwnerOnlyPerms)
    }

    fun protect(plaintext: ByteArray, entropy: ByteArray, description: String): ByteArray {
        if (!Platform.isWindows()) {
            throw UnsupportedOperationException("Windows DPAPI is only available on Windows")
        }
        return try {
            Crypt32Util.cryptProtectData(plaintext, entropy, 0, description, null)
        } catch (e: Throwable) {
            throw IllegalStateException("Failed to protect payload with Windows DPAPI", e)
        }
    }

    fun unprotect(ciphertext: ByteArray, entropy: ByteArray): ByteArray {
        if (!Platform.isWindows()) {
            throw UnsupportedOperationException("Windows DPAPI is only available on Windows")
        }
        if (ciphertext.isEmpty()) {
            throw IllegalStateException("Windows DPAPI payload is empty or corrupted")
        }
        return try {
            Crypt32Util.cryptUnprotectData(ciphertext, entropy, 0, null)
        } catch (e: Throwable) {
            throw IllegalStateException("Failed to verify/unprotect payload with Windows DPAPI", e)
        }
    }

    fun <T> withLockedFile(targetFile: File, block: () -> T): T {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val lockFile = File(targetFile.parentFile ?: File("."), ".${targetFile.name}.lock")
        val lockPath = lockFile.toPath().toAbsolutePath().normalize()
        val canonicalKey = runCatching { lockFile.canonicalPath }.getOrElse { lockPath.toString() }
        val lockKey = if (caseInsensitiveFs) canonicalKey.lowercase(Locale.ROOT) else canonicalKey
        val processLock = localProcessLocks.computeIfAbsent(lockKey) { Any() }
        synchronized(processLock) {
            FileChannel.open(
                lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            ).use { channel ->
                channel.lock().use {
                    return block()
                }
            }
        }
    }

    fun writeUtf8Atomic(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: File(".")
        if (!parent.exists()) {
            parent.mkdirs()
        }
        val safePrefix = ".${targetFile.name}.".let { if (it.length >= 3) it else "${it}tmp" }
        val tmpPath: Path = if (supportsPosix) {
            Files.createTempFile(parent.toPath(), safePrefix, ".tmp", posixOwnerOnlyAttr)
        } else {
            Files.createTempFile(parent.toPath(), safePrefix, ".tmp")
        }
        try {
            val bytes = content.toByteArray(Charsets.UTF_8)
            FileChannel.open(
                tmpPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) {
                    ch.write(buf)
                }
                ch.force(true)
            }
            moveWithTransientRetry(tmpPath, targetFile.toPath())
            if (supportsPosix) {
                // Best-effort directory fsync so the atomic rename entry is durable on POSIX filesystems.
                runCatching {
                    FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { dirCh ->
                        dirCh.force(true)
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmpPath) }
            throw t
        }
    }

    private fun moveWithTransientRetry(source: Path, target: Path) {
        var useAtomic = true
        val maxAttempts = 5
        var lastError: Throwable? = null
        for (attempt in 0 until maxAttempts) {
            try {
                if (useAtomic) {
                    Files.move(
                        source,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } else {
                    Files.move(
                        source,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                return
            } catch (_: AtomicMoveNotSupportedException) {
                useAtomic = false
                // Retry immediately without ATOMIC_MOVE on filesystems that don't support it.
                continue
            } catch (e: AccessDeniedException) {
                lastError = e
            } catch (e: FileSystemException) {
                lastError = e
            }
            if (attempt + 1 < maxAttempts) {
                try {
                    Thread.sleep(25L * (attempt + 1))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to move temp file $source into $target")
    }
}
