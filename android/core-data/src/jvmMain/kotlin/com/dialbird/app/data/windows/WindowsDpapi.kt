package com.dialbird.app.data.windows

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Shared Windows DPAPI + cross-process advisory file-lock + atomic file replacement utilities
 * so `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe` can share config, secrets, and TLS
 * material under `LocalState\Dialbird\` without races or partial writes.
 */
internal object WindowsDpapi {
    private val localProcessLock = Any()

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
        synchronized(localProcessLock) {
            FileChannel.open(
                lockFile.toPath(),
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
        val tmpFile = File(parent, ".${targetFile.name}.${ProcessHandle.current().pid()}.tmp")
        tmpFile.writeText(content, Charsets.UTF_8)
        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
