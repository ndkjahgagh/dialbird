package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared Windows local DVR filesystem resolution + SMB/local media discovery helpers used by both
 * `:dvr-agent` (`WindowsDvrExecutor`, `LanDvrCompanionServer`) and `:app-desktop` (`WindowsRecordingScheduler`).
 */
object WindowsRecordingStorage {

    @Serializable
    data class CompanionStreamFallback(
        val streamUrl: String,
        val userAgent: String = "",
        val sourceId: String = "",
    )

    class ActiveRecordingLock internal constructor(
        private val channel: FileChannel,
        private val lock: FileLock,
        private val registryKey: String,
    ) : Closeable {
        override fun close() {
            try {
                runCatching { lock.release() }
                runCatching { channel.close() }
            } finally {
                activeInProcessLocks.remove(registryKey)
            }
        }
    }

    sealed class RecordingLockAcquireResult {
        data class Acquired(val lock: ActiveRecordingLock) : RecordingLockAcquireResult()
        data object AlreadyHeld : RecordingLockAcquireResult()
        data class InvalidId(val recordingId: String) : RecordingLockAcquireResult()
        data class IoError(val message: String, val cause: Throwable? = null) : RecordingLockAcquireResult()
    }

    private val activeInProcessLocks = ConcurrentHashMap.newKeySet<String>()
    private val lockCheckMutex = Any()
    private val companionVaultLocks = ConcurrentHashMap<String, Any>()
    private val lockTokenRandom = SecureRandom()
    private const val POSIX_PROBE_MAX_SIZE = 4096
    private const val MAX_POSIX_LOCK_ACQUIRE_ATTEMPTS = 5
    private val companionJson = Json { ignoreUnknownKeys = true }
    private val MEDIA_BYTE_EXTENSIONS = setOf("ts", "mp4", "m4s")
    private val TERMINAL_MEDIA_CACHE_STATUSES = setOf(
        Recording.COMPLETE,
        Recording.PARTIAL,
        Recording.FAILED,
        Recording.SKIPPED,
    )
    private const val MAX_TERMINAL_BYTES_CACHE_ENTRIES = 512

    private data class TerminalBytesCacheKey(
        val rootDir: String,
        val configuredRoot: String,
        val recordingId: String,
        val status: String,
        val safDocumentUri: String?,
    )

    internal class MediaSnapshot<T>(val value: T, empty: Boolean, private val created: Long = System.nanoTime()) {
        private val ttlNanos = if (empty) 2_000_000_000L else 30_000_000_000L
        fun fresh(now: Long = System.nanoTime()): Boolean = now - created in 0L until ttlNanos
    }

    private val terminalBytesCacheLock = Any()
    private val terminalBytesCache = object : LinkedHashMap<TerminalBytesCacheKey, MediaSnapshot<Long>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TerminalBytesCacheKey, MediaSnapshot<Long>>?): Boolean =
            size > MAX_TERMINAL_BYTES_CACHE_ENTRIES
    }
    private val terminalPartCountCache = object : LinkedHashMap<TerminalBytesCacheKey, MediaSnapshot<Int>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TerminalBytesCacheKey, MediaSnapshot<Int>>?): Boolean =
            size > MAX_TERMINAL_BYTES_CACHE_ENTRIES
    }

    private val streamParts = object : LinkedHashMap<TerminalBytesCacheKey, MediaSnapshot<List<File>>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<TerminalBytesCacheKey, MediaSnapshot<List<File>>>?,
        ): Boolean = size > 64
    }

    /** Only the part index is cached. The handler still verifies ownership and containment on every request. */
    internal fun streamPartsForRequest(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): List<File> {
        val roots = computeStorageRootPaths(paths, prefs)
        val key = TerminalBytesCacheKey(
            paths.rootDir.absolutePath, roots.configuredRoot.absolutePath,
            recording.id, recording.status, recording.safDocumentUri,
        )
        synchronized(terminalBytesCacheLock) {
            streamParts[key]?.takeIf { it.fresh() }?.let { return it.value }
        }
        val files = resolveLocalPlayableFiles(recording, paths, roots)
        synchronized(terminalBytesCacheLock) {
            streamParts[key] = MediaSnapshot(files, files.isEmpty() || recording.status !in TERMINAL_MEDIA_CACHE_STATUSES)
        }
        return files
    }

    internal fun invalidateCachedLocalMediaBytes(recordingId: String) {
        synchronized(terminalBytesCacheLock) {
            streamParts.keys.removeIf { it.recordingId == recordingId }
            terminalBytesCache.keys.removeIf { it.recordingId == recordingId }
            terminalPartCountCache.keys.removeIf { it.recordingId == recordingId }
        }
    }

    fun lockFileForRecording(paths: WindowsPlatformPaths, recordingId: String): File {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        val locksDir = File(paths.dvrLogsDir, "locks").apply { mkdirs() }
        return File(locksDir, "$recordingId.lock")
    }

    fun acquireRecordingLock(paths: WindowsPlatformPaths, recordingId: String): RecordingLockAcquireResult {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) {
            return RecordingLockAcquireResult.InvalidId(recordingId)
        }
        val locksDir = File(paths.dvrLogsDir, "locks")
        if (!locksDir.exists() && !locksDir.mkdirs() && !locksDir.isDirectory) {
            return RecordingLockAcquireResult.IoError("Unable to create lock directory: ${locksDir.absolutePath}")
        }
        val lockFile = File(locksDir, "$recordingId.lock")
        val key = try {
            lockFile.canonicalPath
        } catch (t: Throwable) {
            return RecordingLockAcquireResult.IoError(
                "Unable to resolve lock file path ${lockFile.absolutePath}: ${t.message}",
                t,
            )
        }
        synchronized(lockCheckMutex) {
            if (!activeInProcessLocks.add(key)) {
                return RecordingLockAcquireResult.AlreadyHeld
            }
            val lockPath = lockFile.toPath()
            val isWindows = com.sun.jna.Platform.isWindows()
            val maxAttempts = if (isWindows) 1 else MAX_POSIX_LOCK_ACQUIRE_ATTEMPTS
            var attempt = 0
            while (attempt < maxAttempts) {
                attempt++
                var channel: FileChannel? = null
                var lock: FileLock? = null
                try {
                    channel = FileChannel.open(
                        lockPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                    )
                    val openedPathKey = if (!isWindows) {
                        readPosixRegularFileAttributes(lockPath)?.fileKey()
                    } else {
                        null
                    }
                    lock = try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    } catch (t: Throwable) {
                        runCatching { channel.close() }
                        activeInProcessLocks.remove(key)
                        return RecordingLockAcquireResult.IoError(
                            "Failed to acquire file lock ${lockFile.absolutePath}: ${t.message}",
                            t,
                        )
                    }
                    if (lock == null) {
                        runCatching { channel.close() }
                        activeInProcessLocks.remove(key)
                        return RecordingLockAcquireResult.AlreadyHeld
                    }
                    if (!isWindows && !verifyPosixLockPathIdentity(channel, lockPath, openedPathKey)) {
                        // Another process unlinked/replaced the lock inode before tryLock() completed; retry on the new path.
                        runCatching { lock.release() }
                        runCatching { channel.close() }
                        continue
                    }
                    return RecordingLockAcquireResult.Acquired(ActiveRecordingLock(channel, lock, key))
                } catch (t: Throwable) {
                    runCatching { lock?.release() }
                    runCatching { channel?.close() }
                    activeInProcessLocks.remove(key)
                    return RecordingLockAcquireResult.IoError(
                        "Failed to open lock file ${lockFile.absolutePath}: ${t.message}",
                        t,
                    )
                }
            }
            activeInProcessLocks.remove(key)
            return RecordingLockAcquireResult.AlreadyHeld
        }
    }

    /**
     * Reads regular-file metadata via `lstat()` (`NOFOLLOW_LINKS`) without opening a file descriptor.
     * Safe to invoke while holding a POSIX `fcntl(F_SETLK)` lock on [lockPath].
     */
    private fun readPosixRegularFileAttributes(lockPath: Path): BasicFileAttributes? =
        runCatching {
            Files.readAttributes(lockPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()?.takeIf { it.isRegularFile }

    private fun nextPosixProbeSize(excluding: Long): Int {
        var candidate = 1 + lockTokenRandom.nextInt(POSIX_PROBE_MAX_SIZE)
        if (candidate.toLong() == excluding) {
            candidate = (candidate % POSIX_PROBE_MAX_SIZE) + 1
        }
        return candidate
    }

    private fun setChannelExactSize(channel: FileChannel, size: Int) {
        channel.truncate(0L)
        channel.position((size - 1).toLong())
        val marker = ByteBuffer.wrap(byteArrayOf(0x5A))
        while (marker.hasRemaining()) {
            channel.write(marker)
        }
    }

    /**
     * On POSIX (Linux/macOS), verifies that our locked [FileChannel] still backs the exact inode at
     * [lockPath] using `lstat()` (`BasicFileAttributes.fileKey()` + size checks) — NEVER opening or
     * closing a second FD on [lockPath], because closing any FD to an inode releases all POSIX
     * `fcntl(F_SETLK)` kernel locks held by the process on that inode (`REG-01`).
     */
    private fun verifyPosixLockPathIdentity(
        channel: FileChannel,
        lockPath: Path,
        expectedFileKey: Any? = null,
    ): Boolean {
        val before = readPosixRegularFileAttributes(lockPath) ?: return false
        val key = before.fileKey()
        if (key != null && expectedFileKey != null && key != expectedFileKey) {
            return false
        }
        val probe1 = nextPosixProbeSize(excluding = before.size())
        setChannelExactSize(channel, probe1)
        val after1 = readPosixRegularFileAttributes(lockPath) ?: return false
        if (after1.fileKey() != key || after1.size() != probe1.toLong()) {
            return false
        }
        val probe2 = nextPosixProbeSize(excluding = probe1.toLong())
        setChannelExactSize(channel, probe2)
        val after2 = readPosixRegularFileAttributes(lockPath) ?: return false
        if (after2.fileKey() != key || after2.size() != probe2.toLong()) {
            return false
        }
        channel.truncate(0L)
        val after3 = readPosixRegularFileAttributes(lockPath) ?: return false
        return after3.fileKey() == key && after3.size() == 0L
    }

    fun tryAcquireRecordingLock(paths: WindowsPlatformPaths, recordingId: String): ActiveRecordingLock? =
        (acquireRecordingLock(paths, recordingId) as? RecordingLockAcquireResult.Acquired)?.lock

    fun isRecordingLockHeld(paths: WindowsPlatformPaths, recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        val lockFile = lockFileForRecording(paths, recordingId)
        val key = lockFile.canonicalPath
        synchronized(lockCheckMutex) {
            if (key in activeInProcessLocks) return true
            if (!lockFile.isFile) return false
            return try {
                FileChannel.open(lockFile.toPath(), StandardOpenOption.WRITE).use { channel ->
                    val lock = try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        return true
                    }
                    if (lock != null) {
                        runCatching { lock.release() }
                        false
                    } else {
                        true
                    }
                }
            } catch (_: NoSuchFileException) {
                false
            } catch (_: Throwable) {
                // Sharing violation / lock contention on Windows indicates active holder.
                true
            }
        }
    }

    /**
     * Returns true when any per-recording lock file under `dvrLogsDir/locks/` is currently held
     * (either in-process or by an out-of-process OS-scheduled `--record` worker).
     */
    fun hasAnyHeldRecordingLock(paths: WindowsPlatformPaths): Boolean {
        val locksDir = File(paths.dvrLogsDir, "locks")
        if (!locksDir.isDirectory) return false
        val lockFiles = locksDir.listFiles { f -> f.isFile && f.name.endsWith(".lock") }.orEmpty()
        for (file in lockFiles) {
            val recordingId = file.name.removeSuffix(".lock")
            if (WindowsTaskScheduler.isValidRecordingId(recordingId) && isRecordingLockHeld(paths, recordingId)) {
                return true
            }
        }
        return false
    }

    /**
     * Deletes a single per-recording `.lock` file if it is not currently held in-process or by another process.
     */
    fun deleteRecordingLockIfIdle(paths: WindowsPlatformPaths, recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        val locksDir = File(paths.dvrLogsDir, "locks")
        val lockFile = File(locksDir, "$recordingId.lock")
        if (!lockFile.isFile) return false
        return tryDeleteUnheldLockFile(lockFile)
    }

    /**
     * Removes unheld `.lock` files under `dvrLogsDir/locks/` whose recording ID is no longer in
     * [activeOrPendingIds] so stale lock files never accumulate indefinitely across completed recordings.
     */
    fun pruneStaleRecordingLocks(
        paths: WindowsPlatformPaths,
        activeOrPendingIds: Set<String>,
    ): Int {
        val locksDir = File(paths.dvrLogsDir, "locks")
        if (!locksDir.isDirectory) return 0
        val lockFiles = locksDir.listFiles { f -> f.isFile && f.name.endsWith(".lock") }.orEmpty()
        var pruned = 0
        for (file in lockFiles) {
            val recordingId = file.name.removeSuffix(".lock")
            if (recordingId in activeOrPendingIds) continue
            if (tryDeleteUnheldLockFile(file)) {
                pruned++
            }
        }
        return pruned
    }

    private fun tryDeleteUnheldLockFile(lockFile: File): Boolean {
        val key = runCatching { lockFile.canonicalPath }.getOrNull() ?: return false
        synchronized(lockCheckMutex) {
            if (key in activeInProcessLocks) return false
            if (!lockFile.isFile) return false
            val lockPath = lockFile.toPath()
            if (!com.sun.jna.Platform.isWindows()) {
                return try {
                    FileChannel.open(lockPath, StandardOpenOption.WRITE).use { channel ->
                        val openedPathKey = readPosixRegularFileAttributes(lockPath)?.fileKey()
                        val lock = try {
                            channel.tryLock()
                        } catch (_: OverlappingFileLockException) {
                            null
                        } ?: return false
                        try {
                            // Verify our locked inode is still the path entry via lstat() (never opening a 2nd FD)
                            // and unlink while STILL holding the kernel lock.
                            if (!verifyPosixLockPathIdentity(channel, lockPath, openedPathKey)) {
                                false
                            } else {
                                Files.deleteIfExists(lockPath)
                            }
                        } finally {
                            runCatching { lock.release() }
                        }
                    }
                } catch (_: Throwable) {
                    false
                }
            }
            val unlocked = try {
                FileChannel.open(lockPath, StandardOpenOption.WRITE).use { channel ->
                    val lock = try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (lock != null) {
                        runCatching { lock.release() }
                        true
                    } else {
                        false
                    }
                }
            } catch (_: Throwable) {
                false
            }
            return unlocked && runCatching { lockFile.delete() }.getOrDefault(false)
        }
    }

    private const val COMPANION_VAULT_KEY = "companion_stream"
    internal const val SHARED_COMPANION_VAULT_FILE_NAME = "companion-streams.vault.json"

    @Serializable
    private data class EncryptedVaultHeader(
        val version: Int = 0,
        val ciphertextBase64: String? = null,
    )

    internal interface CompanionVaultBackend {
        fun write(file: File, key: String, value: String)
        fun read(file: File, key: String): String?
        fun delete(file: File, key: String) {}
    }

    private object DesktopVaultBackend : CompanionVaultBackend {
        override fun write(file: File, key: String, value: String) {
            DesktopCredentialStore(file).setExtraEpgUrl(key, value)
        }

        override fun read(file: File, key: String): String? =
            DesktopCredentialStore(file).getExtraEpgUrl(key).takeIf { it.isNotBlank() }

        override fun delete(file: File, key: String) {
            if (!file.isFile) return
            DesktopCredentialStore(file).deleteExtraEpgUrl(key)
        }
    }

    internal fun sharedCompanionVaultFile(
        paths: WindowsPlatformPaths,
        createDir: Boolean = false,
    ): File {
        val dir = File(paths.dvrLogsDir, "companion-streams")
        if (createDir && !dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, SHARED_COMPANION_VAULT_FILE_NAME)
    }

    private fun legacyCompanionStreamFile(
        paths: WindowsPlatformPaths,
        recordingId: String,
    ): File {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        return File(File(paths.dvrLogsDir, "companion-streams"), "$recordingId.json")
    }

    /**
     * Serializes validation, quarantine, and vault I/O on [vaultFile] across threads and OS processes
     * using a dedicated `.op.lock` sidecar (distinct from `DesktopCredentialStore`'s internal `.lock`
     * so acquiring this outer lock never triggers `OverlappingFileLockException` inside the same JVM).
     */
    private inline fun <T> withCompanionVaultLock(
        vaultFile: File,
        createDir: Boolean,
        block: () -> T,
    ): T {
        val parent = vaultFile.parentFile
        if (createDir && parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val lockKey = runCatching { vaultFile.canonicalPath }.getOrElse { vaultFile.absolutePath }
        val inProcessLock = companionVaultLocks.computeIfAbsent(lockKey) { Any() }
        synchronized(inProcessLock) {
            if (parent == null || !parent.isDirectory) {
                return block()
            }
            val opLockFile = File(parent, ".${vaultFile.name}.op.lock")
            val openedLock = try {
                val ch = FileChannel.open(
                    opLockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
                try {
                    ch to ch.lock()
                } catch (t: Throwable) {
                    runCatching { ch.close() }
                    throw t
                }
            } catch (e: IOException) {
                if (createDir) throw e
                return block()
            }
            val (channel, fileLock) = openedLock
            return try {
                block()
            } finally {
                runCatching { fileLock.release() }
                runCatching { channel.close() }
            }
        }
    }

    private fun isEncryptedVaultFile(file: File): Boolean {
        if (!file.isFile) return false
        val raw = file.readText(Charsets.UTF_8) // An I/O failure must never be mistaken for a corrupt envelope.
        if (raw.isBlank()) return false
        val header = runCatching {
            companionJson.decodeFromString(EncryptedVaultHeader.serializer(), raw)
        }.getOrNull() ?: return false
        return header.version >= 1 && !header.ciphertextBase64.isNullOrBlank()
    }

    private fun quarantineMalformedVault(file: File) {
        if (!file.isFile) return
        val backup = File(file.parentFile, ".${file.name}.corrupt.${System.nanoTime()}")
        runCatching {
            Files.move(file.toPath(), backup.toPath())
        }
    }

    private fun deleteSidecarVaultFiles(file: File) {
        val parent = file.parentFile ?: return
        runCatching { File(parent, ".${file.name}.lock").delete() }
        runCatching { File(parent, ".${file.name}.op.lock").delete() }
        runCatching { File(parent, ".${file.name}.key").delete() }
    }

    fun saveCompanionStreamFallback(
        paths: WindowsPlatformPaths,
        recordingId: String,
        streamUrl: String,
        userAgent: String,
        sourceId: String = "",
    ) {
        saveCompanionStreamFallback(paths, recordingId, streamUrl, userAgent, DesktopVaultBackend, sourceId)
    }

    internal fun saveCompanionStreamFallback(
        paths: WindowsPlatformPaths,
        recordingId: String,
        streamUrl: String,
        userAgent: String,
        vaultBackend: CompanionVaultBackend,
        sourceId: String = "",
    ) {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        val vaultFile = sharedCompanionVaultFile(paths, createDir = true)
        val payload = CompanionStreamFallback(streamUrl = streamUrl, userAgent = userAgent, sourceId = sourceId)
        val encoded = companionJson.encodeToString(CompanionStreamFallback.serializer(), payload)
        withCompanionVaultLock(vaultFile, createDir = true) {
            if (vaultFile.isFile && !isEncryptedVaultFile(vaultFile)) {
                // Remove any corrupted/unencrypted file before writing the encrypted shared vault envelope.
                quarantineMalformedVault(vaultFile)
            }
            vaultBackend.write(vaultFile, recordingId, encoded)
            if (!isEncryptedVaultFile(vaultFile)) {
                quarantineMalformedVault(vaultFile)
                throw IllegalStateException("Companion stream fallback was not persisted as an encrypted vault envelope")
            }
        }
        // Clean up any legacy per-recording file superseded by the shared vault entry.
        val legacyFile = legacyCompanionStreamFile(paths, recordingId)
        if (legacyFile.exists()) {
            runCatching { legacyFile.delete() }
            deleteSidecarVaultFiles(legacyFile)
        }
    }

    fun readCompanionStreamFallback(paths: WindowsPlatformPaths, recordingId: String): CompanionStreamFallback? =
        readCompanionStreamFallback(paths, recordingId, DesktopVaultBackend)

    internal fun readCompanionStreamFallback(
        paths: WindowsPlatformPaths,
        recordingId: String,
        vaultBackend: CompanionVaultBackend,
    ): CompanionStreamFallback? {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return null
        val vaultFile = sharedCompanionVaultFile(paths, createDir = false)
        if (vaultFile.parentFile?.isDirectory == true) {
            withCompanionVaultLock(vaultFile, createDir = false) {
                if (vaultFile.isFile) {
                    if (!runCatching { isEncryptedVaultFile(vaultFile) }.getOrElse { return null }) {
                        quarantineMalformedVault(vaultFile)
                    } else {
                        val fromShared = runCatching {
                            val raw = vaultBackend.read(vaultFile, recordingId) ?: return@runCatching null
                            companionJson.decodeFromString(CompanionStreamFallback.serializer(), raw)
                        }.getOrNull()
                        if (fromShared != null) return fromShared
                    }
                }
            }
        }
        // Backward-compatible read fallback for legacy per-recording `<id>.json` files.
        val legacyFile = legacyCompanionStreamFile(paths, recordingId)
        if (!legacyFile.isFile) return null
        if (!isEncryptedVaultFile(legacyFile)) {
            // Delete/ignore stale unencrypted or non-vault .json payloads on disk.
            runCatching { legacyFile.delete() }
            deleteSidecarVaultFiles(legacyFile)
            return null
        }
        return runCatching {
            val raw = vaultBackend.read(legacyFile, COMPANION_VAULT_KEY) ?: return null
            companionJson.decodeFromString(CompanionStreamFallback.serializer(), raw)
        }.getOrNull()
    }

    fun deleteCompanionStreamFallback(paths: WindowsPlatformPaths, recordingId: String) {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return
        val vaultFile = sharedCompanionVaultFile(paths, createDir = false)
        if (vaultFile.parentFile?.isDirectory == true) {
            withCompanionVaultLock(vaultFile, createDir = false) {
                if (vaultFile.isFile) {
                    if (runCatching { isEncryptedVaultFile(vaultFile) }.getOrElse { return }) {
                        runCatching { DesktopVaultBackend.delete(vaultFile, recordingId) }
                    } else {
                        quarantineMalformedVault(vaultFile)
                    }
                }
            }
        }
        // Also delete any legacy per-recording file and its sidecar lock/key files.
        val legacyFile = legacyCompanionStreamFile(paths, recordingId)
        if (legacyFile.exists()) {
            runCatching { legacyFile.delete() }
        }
        deleteSidecarVaultFiles(legacyFile)
    }

    /**
     * Prunes stale companion fallback entries (both inside the shared vault and legacy per-recording
     * `<id>.json` files) whose recording ID is no longer in [activeOrPendingIds].
     */
    fun pruneStaleCompanionFallbacks(
        paths: WindowsPlatformPaths,
        activeOrPendingIds: Set<String>,
    ): Int {
        val dir = File(paths.dvrLogsDir, "companion-streams")
        if (!dir.isDirectory) return 0
        var pruned = 0
        val vaultFile = File(dir, SHARED_COMPANION_VAULT_FILE_NAME)
        withCompanionVaultLock(vaultFile, createDir = false) {
            if (vaultFile.isFile) {
                if (!runCatching { isEncryptedVaultFile(vaultFile) }.getOrElse { return 0 }) {
                    quarantineMalformedVault(vaultFile)
                } else {
                    runCatching {
                        val store = DesktopCredentialStore(vaultFile)
                        val staleKeys = store.allExtraEpgUrls().keys.filter { it !in activeOrPendingIds }
                        if (staleKeys.isNotEmpty()) {
                            store.setExtraEpgUrlsBatch(staleKeys.associateWith { "" })
                            pruned += staleKeys.size
                        }
                    }
                }
            }
        }
        for (file in dir.listFiles().orEmpty()) {
            if (!file.isFile) continue
            val name = file.name
            if (name == SHARED_COMPANION_VAULT_FILE_NAME || name.startsWith(".")) continue
            if (!name.endsWith(".json")) continue
            val recId = name.removeSuffix(".json")
            if (recId in activeOrPendingIds) continue
            if (runCatching { file.delete() }.getOrDefault(false)) {
                pruned++
            }
            deleteSidecarVaultFiles(file)
        }
        return pruned
    }

    fun parseLocalDirectoryPath(raw: String?): File? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching {
            if (trimmed.startsWith("file:", ignoreCase = true)) {
                File(URI(trimmed))
            } else {
                File(trimmed)
            }
        }.getOrNull()
    }

    fun isValidWritableDirectory(dir: File?): Boolean {
        if (dir == null) return false
        return dir.isDirectory && dir.canWrite()
    }

    /** The configured recording folder (or the default one), whether or not its volume is currently available. */
    fun resolveConfiguredRootDir(paths: WindowsPlatformPaths, prefs: PreferencesStore): File =
        configuredSafTreeDir(prefs) ?: paths.recordingsDir

    /** Folder the recording-folder picker opens in: the configured one, else its nearest existing ancestor. */
    fun resolvePickerInitialDir(paths: WindowsPlatformPaths, prefs: PreferencesStore): File =
        generateSequence(configuredSafTreeDir(prefs)) { it.parentFile }.firstOrNull { it.isDirectory }
            ?: paths.recordingsDir.also { runCatching { paths.ensureDirectories() } }

    /**
     * Root a new capture writes to. A deleted folder is recreated while its parent still exists; when the volume is
     * gone the capture goes to the default folder instead of being lost, and [onDefaultFolderFallback] is called.
     */
    private fun resolveCaptureRootDir(
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        onDefaultFolderFallback: () -> Unit,
    ): File {
        val configured = configuredSafTreeDir(prefs)
        if (configured != null) {
            // Single-level mkdir only: mkdirs would build a missing mount point on the wrong volume.
            if (!configured.exists() && configured.parentFile?.isDirectory == true) configured.mkdir()
            if (isValidWritableDirectory(configured)) return configured
            onDefaultFolderFallback()
        }
        paths.ensureDirectories()
        return paths.recordingsDir
    }

    private fun sanitizeRecordingId(recordingId: String): String =
        recordingId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun isValidSafeId(safeId: String): Boolean =
        safeId.isNotBlank() && safeId != "." && safeId != ".."

    private fun configuredSafTreeDir(prefs: PreferencesStore): File? =
        parseLocalDirectoryPath(prefs.getString(Recording.PREF_DVR_SAF_TREE_URI))

    internal data class StorageRootPaths(
        val configuredRoot: File,
        val protectedRoots: Set<Path>,
        val recordingRoots: Set<Path>,
    )

    private const val MAX_PRIOR_ROOTS = 16

    /** M43: Remembers a previous custom DVR folder URI so changing/resetting folders never orphans earlier recordings. */
    fun recordPriorRootUri(prefs: PreferencesStore, previousUri: String?) {
        val clean = previousUri?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val dir = parseLocalDirectoryPath(clean) ?: return
        val normalized = dir.toURI().toString()
        val existing = prefs.getString(Recording.PREF_DVR_PRIOR_ROOT_URIS)
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && parseLocalDirectoryPath(it)?.toPath()?.normalize() != dir.toPath().normalize() }
            ?.toList()
            .orEmpty()
        val updated = (listOf(normalized) + existing).take(MAX_PRIOR_ROOTS)
        prefs.edit { putString(Recording.PREF_DVR_PRIOR_ROOT_URIS, updated.joinToString("\n")) }
    }

    private fun configuredPriorRootDirs(prefs: PreferencesStore): List<File> =
        prefs.getString(Recording.PREF_DVR_PRIOR_ROOT_URIS)
            ?.lineSequence()
            ?.mapNotNull { parseLocalDirectoryPath(it.trim()) }
            ?.toList()
            .orEmpty()

    internal fun computeStorageRootPaths(
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): StorageRootPaths {
        val safTreeDir = configuredSafTreeDir(prefs)
        // A storage probe must never recreate a missing mount point while discovering prior captures.
        val configuredRoot = safTreeDir?.takeIf { it.isDirectory } ?: paths.recordingsDir
        val recordingsPath = runCatching { paths.recordingsDir.canonicalFile.toPath() }.getOrNull()
        val configuredPath = runCatching { configuredRoot.canonicalFile.toPath() }.getOrNull()
        val safTreePath = safTreeDir?.let { runCatching { it.canonicalFile.toPath() }.getOrNull() }
        // M56: Keep legacy LocalState\Dialbird\Recordings accessible when packaged defaults move to Videos\Dialbird.
        val legacyLocalStateRecordings = paths.rootDir.resolve("Recordings")
        val legacyPath = if (legacyLocalStateRecordings != paths.recordingsDir) {
            runCatching { legacyLocalStateRecordings.canonicalFile.toPath() }.getOrNull()
        } else {
            null
        }

        val recRoots = LinkedHashSet<Path>(6)
        recordingsPath?.let(recRoots::add)
        configuredPath?.let(recRoots::add)
        safTreePath?.let(recRoots::add)
        legacyPath?.let(recRoots::add)
        for (priorDir in configuredPriorRootDirs(prefs)) {
            runCatching { priorDir.canonicalFile.toPath() }.getOrNull()?.let(recRoots::add)
        }

        val protRoots = LinkedHashSet<Path>(8)
        listOf(
            paths.rootDir,
            paths.downloadsDir,
            paths.cacheDir,
            paths.backupsDir,
            paths.dvrLogsDir,
        ).forEach { dir ->
            runCatching { dir.canonicalFile.toPath() }.getOrNull()?.let(protRoots::add)
        }
        protRoots.addAll(recRoots)
        return StorageRootPaths(
            configuredRoot = configuredRoot,
            protectedRoots = protRoots,
            recordingRoots = recRoots,
        )
    }

    /** Prior destinations grant playback access only beneath this recording's verified folder. */
    fun savedPlaybackRoots(
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        recordingId: String,
    ): List<File> {
        val roots = computeStorageRootPaths(paths, prefs)
        val safeId = sanitizeRecordingId(recordingId)
        return buildList {
            add(roots.configuredRoot)
            if (!isValidSafeId(safeId)) return@buildList
            for (root in roots.recordingRoots) {
                val dir = root.resolve(safeId).normalize()
                if (dir.parent != root || roots.protectedRoots.any { it.startsWith(dir) }) continue
                if (dir.toFile().isDirectory && isUnlinkedEntry(dir.toFile())) add(dir.toFile())
            }
        }
    }

    internal fun isVerifiedPerRecordingDir(
        dir: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = isVerifiedPerRecordingDir(dir, recording, computeStorageRootPaths(paths, prefs))

    private fun isVerifiedPerRecordingDir(
        dir: File,
        recording: Recording,
        roots: StorageRootPaths,
    ): Boolean {
        val dirPath = runCatching { dir.canonicalFile.toPath() }.getOrNull() ?: return false
        if (roots.protectedRoots.any { root -> dirPath == root || root.startsWith(dirPath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        val strictlyBeneathRoot = roots.recordingRoots.any { root ->
            dirPath != root && dirPath.startsWith(root) && dirPath.parent == root
        }
        val matchesRecordingFolder = dirPath.fileName?.toString() == safeId
        return strictlyBeneathRoot && matchesRecordingFolder
    }

    internal fun isFileInVerifiedPerRecordingDir(
        file: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = isFileInVerifiedPerRecordingDir(file, recording, computeStorageRootPaths(paths, prefs))

    private fun isFileInVerifiedPerRecordingDir(
        file: File,
        recording: Recording,
        roots: StorageRootPaths,
    ): Boolean {
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        if (roots.protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        return roots.recordingRoots.any { root ->
            val recDir = root.resolve(safeId).normalize()
            filePath != recDir && filePath.startsWith(recDir)
        }
    }

    internal fun isVerifiedDirectMediaFile(
        file: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = isVerifiedDirectMediaFile(file, recording, computeStorageRootPaths(paths, prefs))

    private fun isVerifiedDirectMediaFile(
        file: File,
        recording: Recording,
        roots: StorageRootPaths,
    ): Boolean {
        if (isFileInVerifiedPerRecordingDir(file, recording, roots)) return true
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        if (roots.protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        return roots.recordingRoots.any { root ->
            filePath.parent == root &&
                isMediaByteFile(file) &&
                file.nameWithoutExtension.let { base ->
                    base == safeId || base.startsWith("${safeId}_") || base.startsWith("${safeId}-")
                }
        }
    }

    internal fun isVerifiedPlayableDirectFile(
        file: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = isVerifiedPlayableDirectFile(file, recording, computeStorageRootPaths(paths, prefs))

    private fun isVerifiedPlayableDirectFile(
        file: File,
        recording: Recording,
        roots: StorageRootPaths,
    ): Boolean {
        if (isFileInVerifiedPerRecordingDir(file, recording, roots)) return true
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        if (roots.protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        // Direct-file rows outside the canonical <recordingId> subdirectory are restricted to
        // single media-byte files sitting directly under a verified recording root (never .m3u8
        // playlists or arbitrary parent directories that would expose sibling files).
        return roots.recordingRoots.any { root ->
            filePath.parent == root && isMediaByteFile(file)
        }
    }

    internal fun resolveOwnedMediaBaseDir(
        recording: Recording,
        targetFile: File,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): File? {
        if (!isFileInVerifiedPerRecordingDir(targetFile, recording, paths, prefs)) {
            return null
        }
        return runCatching { targetFile.parentFile?.canonicalFile }.getOrNull()
    }

    fun resolveRecordingDir(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        onDefaultFolderFallback: () -> Unit = {},
    ): File {
        val safeId = sanitizeRecordingId(recording.id)
        require(isValidSafeId(safeId)) { "Invalid recording id: ${recording.id}" }
        return File(resolveCaptureRootDir(paths, prefs, onDefaultFolderFallback), safeId)
    }

    /**
     * Android `Recording.newCaptureDirectory` parity: a capture resumed after a crash/reboot writes into a fresh
     * `session-N` under [baseDir] so the parts captured before the interruption are never overwritten.
     */
    fun newCaptureDirectory(baseDir: File): File {
        if (baseDir.listFiles().isNullOrEmpty()) return baseDir
        val lastSession = baseDir.listFiles { f -> f.isDirectory && f.name.startsWith("session-") }
            .orEmpty()
            .mapNotNull { it.name.removePrefix("session-").toIntOrNull() }
            .maxOrNull() ?: 0
        return File(baseDir, "session-${lastSession + 1}")
    }

    fun candidateRecordingDirs(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): List<File> = candidateRecordingDirs(recording, paths, computeStorageRootPaths(paths, prefs))

    private fun candidateRecordingDirs(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): List<File> {
        val candidates = LinkedHashSet<File>()
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { uriTarget ->
            // Never fall back to uriTarget.parentFile: moving a recording out of a custom root
            // would otherwise expose the custom root and all sibling recordings to deletion.
            if (uriTarget.isDirectory && isVerifiedPerRecordingDir(uriTarget, recording, roots)) {
                candidates.add(uriTarget)
            }
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (isValidSafeId(safeId)) {
            val configuredDir = File(roots.configuredRoot, safeId)
            if (isVerifiedPerRecordingDir(configuredDir, recording, roots)) {
                candidates.add(configuredDir)
            }
            runCatching { paths.dvrRecordingDir(recording.id) }.getOrNull()?.let { defaultDir ->
                if (isVerifiedPerRecordingDir(defaultDir, recording, roots)) {
                    candidates.add(defaultDir)
                }
            }
        }
        return candidates.toList()
    }

    fun resolveLocalPlayableFiles(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): List<File> = resolveLocalPlayableFiles(recording, paths, computeStorageRootPaths(paths, prefs))

    internal fun resolveLocalPlayableFiles(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): List<File> {
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { direct ->
            if (direct.isFile) {
                return if (isVerifiedPlayableDirectFile(direct, recording, roots) && isPlayableMediaFile(direct)) {
                    listOf(direct)
                } else {
                    emptyList()
                }
            }
        }
        for (dir in candidateRecordingDirs(recording, paths, roots)) {
            if (!dir.isDirectory) continue
            val found = collectPlayableFilesInDir(dir)
            if (found.isNotEmpty()) return found
        }
        return legacyPlaybackDir(recording, paths, roots)?.let(::collectPlayableFilesInDir).orEmpty()
    }

    // Keep this read-only fallback separate from candidateRecordingDirs, which also drives deletion.
    private fun legacyPlaybackDir(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): File? {
        if (!recording.safDocumentUri.isNullOrBlank() || !paths.asDesktopPaths().usesPackagedMediaDefaults) return null
        val legacy = paths.asDesktopPaths().legacyMediaDirsForPlayback().firstOrNull { it.name == "Recordings" } ?: return null
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return null
        return legacy.resolve(safeId).takeIf { isVerifiedPerRecordingDir(it, recording, roots) }
    }

    internal fun localPlayablePartCount(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): Int {
        val cacheKey = if (recording.status in TERMINAL_MEDIA_CACHE_STATUSES) {
            TerminalBytesCacheKey(
                rootDir = paths.rootDir.absolutePath,
                configuredRoot = roots.configuredRoot.absolutePath,
                recordingId = recording.id,
                status = recording.status,
                safDocumentUri = recording.safDocumentUri,
            )
        } else {
            null
        }
        if (cacheKey != null) {
            synchronized(terminalBytesCacheLock) {
                terminalPartCountCache[cacheKey]?.takeIf { it.fresh() }?.let { return it.value }
            }
        }
        val count = resolveLocalPlayableFiles(recording, paths, roots).size
        if (cacheKey != null) {
            synchronized(terminalBytesCacheLock) {
                terminalPartCountCache[cacheKey] = MediaSnapshot(count, count == 0)
            }
        }
        return count
    }

    fun collectPlayableFilesInDir(dir: File): List<File> {
        if (!dir.isDirectory || !isUnlinkedEntry(dir)) return emptyList()
        val sessions = dir.listFiles { f -> f.name.startsWith("session-") && f.isDirectory && isUnlinkedEntry(f) }
            .orEmpty()
            .sortedWith(naturalFileComparator)
        val ordered = ArrayList<File>()
        // Chronological order (Android `mediaParts` parity): the first capture writes into the recording
        // directory itself, failover rotations and resumed captures follow in session-1, session-2, ...
        val topPlaylist = findPlayableHlsPlaylist(dir)
        if (topPlaylist != null) {
            ordered.add(topPlaylist)
        } else {
            ordered.addAll(
                dir.listFiles { f -> f.isFile && isUnlinkedEntry(f) && isPlayableTsPart(f) }
                    .orEmpty()
                    .sortedWith(naturalFileComparator),
            )
        }
        if (sessions.isNotEmpty()) {
            for (session in sessions) {
                val playlist = findPlayableHlsPlaylist(session)
                if (playlist != null) {
                    ordered.add(playlist)
                } else {
                    ordered.addAll(
                        session.listFiles { f -> f.isFile && isUnlinkedEntry(f) && isPlayableTsPart(f) }
                            .orEmpty()
                            .sortedWith(naturalFileComparator),
                    )
                }
            }
        }
        return ordered.distinctBy { it.canonicalPath }
    }

    fun localMediaBytes(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Long = localMediaBytes(recording, paths, computeStorageRootPaths(paths, prefs))

    internal fun localMediaBytes(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): Long {
        val cacheKey = if (recording.status in TERMINAL_MEDIA_CACHE_STATUSES) {
            TerminalBytesCacheKey(
                rootDir = paths.rootDir.absolutePath,
                configuredRoot = roots.configuredRoot.absolutePath,
                recordingId = recording.id,
                status = recording.status,
                safDocumentUri = recording.safDocumentUri,
            )
        } else {
            null
        }
        if (cacheKey != null) {
            synchronized(terminalBytesCacheLock) {
                terminalBytesCache[cacheKey]?.takeIf { it.fresh() }?.let { return it.value }
            }
        }

        val computed = computeLocalMediaBytes(recording, paths, roots)
        if (cacheKey != null) {
            synchronized(terminalBytesCacheLock) {
                terminalBytesCache[cacheKey] = MediaSnapshot(computed, computed == 0L)
            }
        }
        return computed
    }

    private fun computeLocalMediaBytes(
        recording: Recording,
        paths: WindowsPlatformPaths,
        roots: StorageRootPaths,
    ): Long {
        for (dir in candidateRecordingDirs(recording, paths, roots)) {
            if (!dir.isDirectory) continue
            val mediaBytes = sumMediaBytesInDirectory(dir)
            if (mediaBytes > 0L) return mediaBytes
        }
        legacyPlaybackDir(recording, paths, roots)?.let { if (it.isDirectory) return sumMediaBytesInDirectory(it) }
        val direct = parseLocalDirectoryPath(recording.safDocumentUri)
        return if (direct != null &&
            direct.isFile &&
            isMediaByteFile(direct) &&
            isVerifiedPlayableDirectFile(direct, recording, roots)
        ) {
            direct.length()
        } else {
            0L
        }
    }

    private fun sumMediaBytesInDirectory(directory: File): Long {
        val root = directory.toPath().toAbsolutePath()
        if (Files.isSymbolicLink(root)) return 0L
        val expectedRoot = runCatching {
            root.parent?.toRealPath()?.resolve(root.fileName)
        }.getOrNull() ?: return 0L
        val actualRoot = runCatching { root.toRealPath() }.getOrNull() ?: return 0L
        if (actualRoot != expectedRoot) return 0L

        var total = 0L
        runCatching {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                    if (dir == root) return FileVisitResult.CONTINUE
                    val expectedDir = expectedRoot.resolve(root.relativize(dir))
                    val realDir = runCatching { dir.toRealPath() }.getOrNull()
                    return if (realDir == expectedDir) {
                        FileVisitResult.CONTINUE
                    } else {
                        FileVisitResult.SKIP_SUBTREE
                    }
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val name = file.fileName?.toString() ?: return FileVisitResult.CONTINUE
                    val dot = name.lastIndexOf('.')
                    if (dot > 0 && dot < name.length - 1) {
                        val ext = name.substring(dot + 1).lowercase(java.util.Locale.ROOT)
                        if (ext in MEDIA_BYTE_EXTENSIONS) {
                            total += attrs.size()
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        }
        return total
    }

    fun hasLocalMediaParts(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = resolveLocalPlayableFiles(recording, paths, prefs).isNotEmpty()

    /**
     * D04: Tri-state result for probing whether a recording has a leading NAS media part at slot 0.
     * [Unreachable] and [Absent] MUST preserve slot 0 in companion manifests and stream addressing
     * so local continuations NEVER shift into slot 0.
     */
    sealed class LeadingNasPartResult {
        data class Present(val relativePath: String, val sizeBytes: Long) : LeadingNasPartResult()
        data object Absent : LeadingNasPartResult()
        data class Unreachable(val relativePath: String) : LeadingNasPartResult()
    }

    /** D04: Explicit tri-state availability for each immutable companion recording slot. */
    enum class RecordingSegmentStatus {
        PRESENT,
        UNREACHABLE,
        ABSENT,
    }

    /**
     * D04: Stable companion recording slot descriptor preserving [slotIndex] across NAS outages,
     * confirmed NAS deletion, and share mismatches so a previously issued `?part=0` URL never
     * silently resolves to `part1_local`.
     */
    data class RecordingSegmentSlot(
        val segmentId: String,
        val slotIndex: Int,
        val storage: String,
        val status: RecordingSegmentStatus,
        val fileName: String,
        val sizeBytes: Long,
        val localFile: File? = null,
        val smbRelativePath: String? = null,
    ) {
        val availabilityString: String
            get() = when (status) {
                RecordingSegmentStatus.PRESENT -> "available"
                RecordingSegmentStatus.UNREACHABLE -> "unavailable"
                RecordingSegmentStatus.ABSENT -> "absent"
            }
    }

    const val NAS_LEAD_SEGMENT_ID = "seg_nas_0"

    /** True when [recording] originally bound slot 0 to a leading NAS media file (D04). */
    fun hasLeadingNasSlot(recording: Recording): Boolean =
        !recording.smbRelativePath.isNullOrBlank()

    /**
     * Builds stable, non-shifting segment slots for [recording] (D04):
     * - When [hasLeadingNasSlot] is true, slot 0 is ALWAYS [NAS_LEAD_SEGMENT_ID] with status
     *   [RecordingSegmentStatus.PRESENT], [RecordingSegmentStatus.UNREACHABLE], or
     *   [RecordingSegmentStatus.ABSENT] (tombstone), and local continuations ALWAYS occupy
     *   slot indices `1, 2, ...`.
     * - When [hasLeadingNasSlot] is false, local files occupy slot indices `0, 1, ...`.
     */
    fun resolveStableSegmentSlots(
        recording: Recording,
        localFiles: List<File>,
        nasProbe: LeadingNasPartResult,
    ): List<RecordingSegmentSlot> {
        val hasNasLead = hasLeadingNasSlot(recording)
        val out = ArrayList<RecordingSegmentSlot>(localFiles.size + if (hasNasLead) 1 else 0)
        if (hasNasLead) {
            val rel = recording.smbRelativePath!!.trim()
            val name = rel.substringAfterLast('/').substringAfterLast('\\')
            val (status, sizeBytes) = when (nasProbe) {
                is LeadingNasPartResult.Present -> RecordingSegmentStatus.PRESENT to nasProbe.sizeBytes
                is LeadingNasPartResult.Unreachable -> RecordingSegmentStatus.UNREACHABLE to 0L
                LeadingNasPartResult.Absent -> RecordingSegmentStatus.ABSENT to 0L
            }
            out.add(
                RecordingSegmentSlot(
                    segmentId = NAS_LEAD_SEGMENT_ID,
                    slotIndex = 0,
                    storage = "nas",
                    status = status,
                    fileName = name,
                    sizeBytes = sizeBytes,
                    localFile = null,
                    smbRelativePath = rel,
                ),
            )
        }
        val offset = if (hasNasLead) 1 else 0
        for ((idx, file) in localFiles.withIndex()) {
            out.add(
                RecordingSegmentSlot(
                    segmentId = localSegmentId(file, localFiles),
                    slotIndex = idx + offset,
                    storage = "local",
                    status = RecordingSegmentStatus.PRESENT,
                    fileName = file.name,
                    sizeBytes = runCatching { file.length() }.getOrDefault(0L),
                    localFile = file,
                    smbRelativePath = null,
                ),
            )
        }
        return out
    }

    /** Deterministic 16-hex manifest revision over immutable segment IDs, slot indices, storage, and status (D04). */
    fun computeSegmentManifestRevision(rec: Recording, slots: List<RecordingSegmentSlot>): String {
        val canonical = buildString {
            append(rec.id).append('|').append(rec.status).append('|')
            for (slot in slots) {
                append(slot.segmentId).append(':')
                    .append(slot.slotIndex).append(':')
                    .append(slot.storage).append(':')
                    .append(slot.availabilityString).append(';')
            }
        }
        val digest = PlatformCrypto.sha256(canonical.encodeToByteArray())
        val hex = "0123456789abcdef"
        return buildString(16) {
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                append(hex[b ushr 4])
                append(hex[b and 0x0F])
            }
        }
    }

    /** Returns an immutable segment identifier for a local continuation file (D04). */
    fun localSegmentId(file: File, allLocalFiles: List<File> = emptyList()): String {
        val hasDuplicateName = allLocalFiles.size > 1 &&
            allLocalFiles.count { it.name.equals(file.name, ignoreCase = true) } > 1
        val parentName = file.parentFile?.name.orEmpty()
        return if (hasDuplicateName && parentName.startsWith("session-")) {
            "seg_local_${parentName}_${file.name}"
        } else {
            "seg_local_${file.name}"
        }
    }

    /**
     * Probes whether [recording] has a leading NAS media part using tri-state [SmbSizeResult] (D04):
     * - Blank [Recording.smbRelativePath], unconfigured SMB, or mismatched target -> [LeadingNasPartResult.Absent].
     * - [SmbSizeResult.Found] with `bytes >= MIN_VALID_TS_BYTES` -> [LeadingNasPartResult.Present].
     * - [SmbSizeResult.Found] with `bytes < MIN_VALID_TS_BYTES` or [SmbSizeResult.NotFound] -> [LeadingNasPartResult.Absent].
     * - [SmbSizeResult.Unreachable] (or thrown probe error) -> [LeadingNasPartResult.Unreachable].
     */
    fun probeLeadingNasPart(
        recording: Recording,
        localParts: List<File>,
        smbConfig: SmbDvrConfig,
        probe: (SmbDvrConfig, String) -> SmbSizeResult = { cfg, rel -> SmbRecordingStorage.recordingSizeResult(cfg, rel) },
    ): LeadingNasPartResult {
        val rel = recording.smbRelativePath?.takeIf { it.isNotBlank() } ?: return LeadingNasPartResult.Absent
        if (!smbConfig.isConfigured || !recording.matchesSmbConfig(smbConfig)) return LeadingNasPartResult.Absent
        return when (val res = runCatching { probe(smbConfig, rel) }.getOrElse { SmbSizeResult.Unreachable }) {
            is SmbSizeResult.Found -> {
                if (res.bytes >= Recording.MIN_VALID_TS_BYTES) {
                    LeadingNasPartResult.Present(rel, res.bytes)
                } else {
                    LeadingNasPartResult.Absent
                }
            }
            SmbSizeResult.NotFound -> LeadingNasPartResult.Absent
            SmbSizeResult.Unreachable -> LeadingNasPartResult.Unreachable(rel)
        }
    }

    /**
     * D-24 / D04 (Android `resolvePlaybackUris` parity): a capture that started on the NAS and continued into local
     * parts plays its NAS part first, then the local parts. Returns the NAS relative path that leads playback when
     * [localFiles] exist and the NAS part is present OR temporarily unreachable (`sizeProbe` returns `null`), so
     * local continuations NEVER shift into slot 0 during transient NAS outages. Returns `null` only when the NAS
     * path is blank, target-mismatched, or confirmed absent/empty (`< MIN_VALID_TS_BYTES`, e.g. `0L`).
     */
    fun leadingNasPartRelativePath(
        recording: Recording,
        localFiles: List<File>,
        smbConfig: SmbDvrConfig,
        sizeProbe: (SmbDvrConfig, String) -> Long? = { cfg, rel ->
            when (val res = SmbRecordingStorage.recordingSizeResult(cfg, rel)) {
                is SmbSizeResult.Found -> res.bytes
                SmbSizeResult.NotFound -> 0L
                SmbSizeResult.Unreachable -> null
            }
        },
    ): String? {
        if (localFiles.isEmpty()) return null
        val rel = recording.smbRelativePath?.takeIf { it.isNotBlank() } ?: return null
        if (!smbConfig.isConfigured || !recording.matchesSmbConfig(smbConfig)) return null
        val bytes = try {
            sizeProbe(smbConfig, rel)
        } catch (_: Throwable) {
            null
        }
        return when {
            bytes == null -> rel
            bytes >= Recording.MIN_VALID_TS_BYTES -> rel
            else -> null
        }
    }

    fun isChasePlayReady(
        recording: Recording,
        paths: WindowsPlatformPaths,
        smbConfig: SmbDvrConfig,
        prefs: PreferencesStore,
    ): Boolean {
        val localReady = localMediaBytes(recording, paths, prefs) >= Recording.CHASE_PLAY_MIN_BYTES
        if (localReady) return true
        val rel = recording.smbRelativePath?.takeIf { it.isNotBlank() } ?: return false
        if (!smbConfig.isConfigured || !recording.matchesSmbConfig(smbConfig)) return false
        val remoteBytes = runCatching { SmbRecordingStorage.recordingByteSize(smbConfig, rel) }.getOrNull() ?: 0L
        return remoteBytes >= Recording.CHASE_PLAY_MIN_BYTES
    }

    fun deleteLocalMedia(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ) {
        deleteLocalMediaResult(recording, paths, prefs)
    }

    fun deleteLocalMediaResult(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean {
        invalidateCachedLocalMediaBytes(recording.id)
        val roots = computeStorageRootPaths(paths, prefs)
        var allDeleted = true
        var handledExplicitLocalUri = false
        val explicitTarget = parseLocalDirectoryPath(recording.safDocumentUri)
        if (explicitTarget != null && !explicitTarget.exists() && explicitTarget.parentFile?.isDirectory != true) return false
        explicitTarget?.let { direct ->
            if (direct.isFile && isVerifiedDirectMediaFile(direct, recording, roots)) {
                handledExplicitLocalUri = true
                val deleted = runCatching { direct.delete() }.getOrDefault(false)
                if (!deleted && direct.exists()) {
                    allDeleted = false
                }
            }
        }
        for (dir in candidateRecordingDirs(recording, paths, roots)) {
            if (dir.isDirectory && isVerifiedPerRecordingDir(dir, recording, roots)) {
                if (explicitTarget != null &&
                    runCatching { dir.canonicalFile == explicitTarget.canonicalFile }.getOrDefault(false)
                ) {
                    handledExplicitLocalUri = true
                }
                val deleted = runCatching { deleteRecordingDirectory(dir); true }.getOrDefault(false)
                if (!deleted && dir.exists()) {
                    allDeleted = false
                }
            }
        }
        // M43: Fail closed instead of reporting success when an explicit local safDocumentUri still
        // exists on disk outside the current/prior verified roots (e.g. legacy folder change before M43).
        if (!handledExplicitLocalUri && explicitTarget != null && explicitTarget.exists()) {
            allDeleted = false
        }
        return allDeleted
    }

    // Windows directory junctions may look like ordinary directories to NOFOLLOW_LINKS.
    private fun isUnlinkedEntry(file: File): Boolean = runCatching {
        val path = file.toPath().toAbsolutePath()
        !Files.isSymbolicLink(path) && path.toRealPath() == path.parent.toRealPath().resolve(path.fileName)
    }.getOrDefault(false)

    private fun deleteRecordingDirectory(directory: File) {
        val root = directory.toPath().toAbsolutePath()
        val expectedRoot = root.parent.toRealPath().resolve(root.fileName)
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir.toRealPath() == expectedRoot.resolve(root.relativize(dir))) return FileVisitResult.CONTINUE
                Files.delete(dir)
                return FileVisitResult.SKIP_SUBTREE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun buildSafeSmbFileName(recording: Recording): String {
        val base = SmbRecordingStorage.sanitizeAsciiFileComponent(recording.title, 64, "recording")
        val shortId = SmbRecordingStorage.sanitizeAsciiFileComponent(recording.id.take(12), 12, "rec")
        return "${base}_${shortId}.ts"
    }

    private val MASTER_URI_ATTR_RE = Regex("""URI="([^"]+)"""")

    private fun isValidMasterHlsPlaylist(dir: File, master: File): Boolean {
        if (!master.isFile || master.length() <= 0L || !isUnlinkedEntry(master)) return false
        val text = runCatching { master.readText() }.getOrNull() ?: return false
        if (!text.contains("#EXT-X-STREAM-INF")) return false
        val dirCanonical = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        val childUris = LinkedHashSet<String>()
        val lines = text.lineSequence().map { it.trim() }.toList()
        var expectVariantUri = false
        for (line in lines) {
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    expectVariantUri = true
                }
                if (line.startsWith("#EXT-X-MEDIA")) {
                    MASTER_URI_ATTR_RE.find(line)?.groupValues?.getOrNull(1)?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { childUris.add(it) }
                }
            } else if (expectVariantUri) {
                childUris.add(line)
                expectVariantUri = false
            }
        }
        if (childUris.isEmpty()) return false
        for (rawUri in childUris) {
            if (rawUri.contains("://") || rawUri.startsWith("/") || rawUri.contains("..")) return false
            val child = runCatching { File(dir, rawUri).canonicalFile }.getOrNull() ?: return false
            if (child.parentFile != dirCanonical && !child.path.startsWith(dirCanonical.path + File.separator)) return false
            if (!child.isFile || child.length() <= 0L || !isUnlinkedEntry(child)) return false
            val childText = runCatching { java.nio.file.Files.readString(child.toPath()) }.getOrNull() ?: return false
            if (!childText.contains("#EXTINF")) return false
        }
        return true
    }

    private fun findPlayableHlsPlaylist(dir: File): File? {
        val playlists = dir.listFiles { f -> f.isFile && f.extension.equals("m3u8", ignoreCase = true) && isUnlinkedEntry(f) }
            .orEmpty()
            .sortedWith(naturalFileComparator)
        if (playlists.isEmpty()) return null
        // H04: prefer recorder-generated master index.m3u8 (connecting dual-track video + audio) when valid.
        val preferredMaster = playlists.firstOrNull { it.name.equals("index.m3u8", ignoreCase = true) && isValidMasterHlsPlaylist(dir, it) }
            ?: playlists.firstOrNull { isValidMasterHlsPlaylist(dir, it) }
        if (preferredMaster != null) return preferredMaster
        // Preserve single-track / index.m3u8 media-playlist fallback.
        val indexMedia = playlists.firstOrNull { f ->
            f.name.equals("index.m3u8", ignoreCase = true) && f.length() > 0L &&
                runCatching { java.nio.file.Files.readString(f.toPath()).contains("#EXTINF") }.getOrDefault(false)
        }
        if (indexMedia != null) return indexMedia
        return playlists.firstOrNull { f ->
            f.length() > 0L && runCatching { java.nio.file.Files.readString(f.toPath()).contains("#EXTINF") }.getOrDefault(false)
        }
    }

    private fun isMediaByteFile(file: File): Boolean =
        file.extension.lowercase(java.util.Locale.ROOT) in MEDIA_BYTE_EXTENSIONS

    private fun isPlayableTsPart(file: File): Boolean =
        file.extension.equals("ts", ignoreCase = true) &&
            !file.name.startsWith("seg_", ignoreCase = true) &&
            file.length() >= Recording.MIN_VALID_TS_BYTES

    private fun isPlayableMediaFile(file: File): Boolean = when (file.extension.lowercase(java.util.Locale.ROOT)) {
        "ts" -> file.length() >= Recording.MIN_VALID_TS_BYTES
        "mp4", "m4s" -> file.length() > 0L
        "m3u8" -> file.length() > 0L
        else -> false
    }

    private val NATURAL_DIGITS_RE = Regex("(\\d+)")

    private val naturalFileComparator = Comparator<File> { a, b ->
        val na = NATURAL_DIGITS_RE.findAll(a.name).lastOrNull()?.value?.toLongOrNull()
        val nb = NATURAL_DIGITS_RE.findAll(b.name).lastOrNull()?.value?.toLongOrNull()
        if (na != null && nb != null && na != nb) na.compareTo(nb)
        else a.name.compareTo(b.name, ignoreCase = true)
    }
}
