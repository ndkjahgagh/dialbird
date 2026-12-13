package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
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
    private val companionJson = Json { ignoreUnknownKeys = true }
    private val MEDIA_BYTE_EXTENSIONS = setOf("ts", "mp4", "m4s")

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
            var channel: FileChannel? = null
            return try {
                channel = FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
                val lock = try {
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
                    RecordingLockAcquireResult.AlreadyHeld
                } else {
                    RecordingLockAcquireResult.Acquired(ActiveRecordingLock(channel, lock, key))
                }
            } catch (t: Throwable) {
                runCatching { channel?.close() }
                activeInProcessLocks.remove(key)
                RecordingLockAcquireResult.IoError(
                    "Failed to open lock file ${lockFile.absolutePath}: ${t.message}",
                    t,
                )
            }
        }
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

    private const val COMPANION_VAULT_KEY = "companion_stream"

    @Serializable
    private data class EncryptedVaultHeader(
        val version: Int = 0,
        val ciphertextBase64: String? = null,
    )

    internal interface CompanionVaultBackend {
        fun write(file: File, key: String, value: String)
        fun read(file: File, key: String): String?
    }

    private object DesktopVaultBackend : CompanionVaultBackend {
        override fun write(file: File, key: String, value: String) {
            DesktopCredentialStore(file).setExtraEpgUrl(key, value)
        }

        override fun read(file: File, key: String): String? =
            DesktopCredentialStore(file).getExtraEpgUrl(key).takeIf { it.isNotBlank() }
    }

    private fun companionStreamFile(
        paths: WindowsPlatformPaths,
        recordingId: String,
        createDir: Boolean = false,
    ): File {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        val dir = File(paths.dvrLogsDir, "companion-streams")
        if (createDir && !dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, "$recordingId.json")
    }

    private fun isEncryptedVaultFile(file: File): Boolean {
        if (!file.isFile) return false
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return false
        if (raw.isBlank()) return false
        val header = runCatching {
            companionJson.decodeFromString(EncryptedVaultHeader.serializer(), raw)
        }.getOrNull() ?: return false
        return header.version >= 1 && !header.ciphertextBase64.isNullOrBlank()
    }

    private fun deleteSidecarVaultFiles(file: File) {
        val parent = file.parentFile ?: return
        runCatching { File(parent, ".${file.name}.lock").delete() }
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
        val file = companionStreamFile(paths, recordingId, createDir = true)
        if (file.isFile && !isEncryptedVaultFile(file)) {
            // Remove any legacy plaintext JSON before writing the encrypted vault envelope.
            runCatching { file.delete() }
        }
        val payload = CompanionStreamFallback(streamUrl = streamUrl, userAgent = userAgent, sourceId = sourceId)
        val encoded = companionJson.encodeToString(CompanionStreamFallback.serializer(), payload)
        vaultBackend.write(file, COMPANION_VAULT_KEY, encoded)
        if (!isEncryptedVaultFile(file)) {
            runCatching { file.delete() }
            throw IllegalStateException("Companion stream fallback was not persisted as an encrypted vault envelope")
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
        val file = companionStreamFile(paths, recordingId, createDir = false)
        if (!file.isFile) return null
        if (!isEncryptedVaultFile(file)) {
            // Delete/ignore stale unencrypted or non-vault .json payloads on disk.
            runCatching { file.delete() }
            deleteSidecarVaultFiles(file)
            return null
        }
        return runCatching {
            val raw = vaultBackend.read(file, COMPANION_VAULT_KEY) ?: return null
            companionJson.decodeFromString(CompanionStreamFallback.serializer(), raw)
        }.getOrNull()
    }

    fun deleteCompanionStreamFallback(paths: WindowsPlatformPaths, recordingId: String) {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return
        val file = companionStreamFile(paths, recordingId, createDir = false)
        runCatching { file.delete() }
        deleteSidecarVaultFiles(file)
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
        if (dir.exists()) return dir.isDirectory && dir.canWrite()
        return runCatching { dir.mkdirs() }.getOrDefault(false) && dir.isDirectory && dir.canWrite()
    }

    fun resolveConfiguredRootDir(paths: WindowsPlatformPaths, prefs: PreferencesStore): File {
        val configured = parseLocalDirectoryPath(prefs.getString(Recording.PREF_DVR_SAF_TREE_URI))
        if (configured != null && isValidWritableDirectory(configured)) {
            return configured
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

    private fun protectedRootPaths(paths: WindowsPlatformPaths, prefs: PreferencesStore): Set<Path> {
        val roots = LinkedHashSet<Path>()
        listOfNotNull(
            paths.rootDir,
            paths.recordingsDir,
            paths.downloadsDir,
            paths.cacheDir,
            paths.backupsDir,
            paths.dvrLogsDir,
            resolveConfiguredRootDir(paths, prefs),
            configuredSafTreeDir(prefs),
        ).forEach { dir ->
            runCatching { dir.canonicalFile.toPath() }.getOrNull()?.let(roots::add)
        }
        return roots
    }

    private fun recordingRootPaths(paths: WindowsPlatformPaths, prefs: PreferencesStore): Set<Path> {
        val roots = LinkedHashSet<Path>()
        listOfNotNull(
            paths.recordingsDir,
            resolveConfiguredRootDir(paths, prefs),
            configuredSafTreeDir(prefs),
        ).forEach { dir ->
            runCatching { dir.canonicalFile.toPath() }.getOrNull()?.let(roots::add)
        }
        return roots
    }

    internal fun isVerifiedPerRecordingDir(
        dir: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean {
        val dirPath = runCatching { dir.canonicalFile.toPath() }.getOrNull() ?: return false
        val protectedRoots = protectedRootPaths(paths, prefs)
        if (protectedRoots.any { root -> dirPath == root || root.startsWith(dirPath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        val recRoots = recordingRootPaths(paths, prefs)
        val strictlyBeneathRoot = recRoots.any { root ->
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
    ): Boolean {
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        val protectedRoots = protectedRootPaths(paths, prefs)
        if (protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        val recRoots = recordingRootPaths(paths, prefs)
        return recRoots.any { root ->
            val recDir = root.resolve(safeId).normalize()
            filePath != recDir && filePath.startsWith(recDir)
        }
    }

    internal fun isVerifiedDirectMediaFile(
        file: File,
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean {
        if (isFileInVerifiedPerRecordingDir(file, recording, paths, prefs)) return true
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        val protectedRoots = protectedRootPaths(paths, prefs)
        if (protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        val recRoots = recordingRootPaths(paths, prefs)
        return recRoots.any { root ->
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
    ): Boolean {
        if (isFileInVerifiedPerRecordingDir(file, recording, paths, prefs)) return true
        val filePath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return false
        val protectedRoots = protectedRootPaths(paths, prefs)
        if (protectedRoots.any { root -> filePath == root || root.startsWith(filePath) }) {
            return false
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (!isValidSafeId(safeId)) return false
        val recRoots = recordingRootPaths(paths, prefs)
        // Direct-file rows outside the canonical <recordingId> subdirectory are restricted to
        // single media-byte files sitting directly under a verified recording root (never .m3u8
        // playlists or arbitrary parent directories that would expose sibling files).
        return recRoots.any { root ->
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
    ): File {
        val root = resolveConfiguredRootDir(paths, prefs)
        val safeId = sanitizeRecordingId(recording.id)
        require(isValidSafeId(safeId)) { "Invalid recording id: ${recording.id}" }
        return File(root, safeId)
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
    ): List<File> {
        val candidates = LinkedHashSet<File>()
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { uriTarget ->
            // Never fall back to uriTarget.parentFile: moving a recording out of a custom root
            // would otherwise expose the custom root and all sibling recordings to deletion.
            if (uriTarget.isDirectory && isVerifiedPerRecordingDir(uriTarget, recording, paths, prefs)) {
                candidates.add(uriTarget)
            }
        }
        val safeId = sanitizeRecordingId(recording.id)
        if (isValidSafeId(safeId)) {
            val configuredDir = resolveRecordingDir(recording, paths, prefs)
            if (isVerifiedPerRecordingDir(configuredDir, recording, paths, prefs)) {
                candidates.add(configuredDir)
            }
            runCatching { paths.dvrRecordingDir(recording.id) }.getOrNull()?.let { defaultDir ->
                if (isVerifiedPerRecordingDir(defaultDir, recording, paths, prefs)) {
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
    ): List<File> {
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { direct ->
            if (direct.isFile) {
                return if (isVerifiedPlayableDirectFile(direct, recording, paths, prefs) && isPlayableMediaFile(direct)) {
                    listOf(direct)
                } else {
                    emptyList()
                }
            }
        }
        for (dir in candidateRecordingDirs(recording, paths, prefs)) {
            if (!dir.isDirectory) continue
            val found = collectPlayableFilesInDir(dir)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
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
    ): Long {
        for (dir in candidateRecordingDirs(recording, paths, prefs)) {
            if (!dir.isDirectory) continue
            val mediaBytes = dir.walkTopDown()
                .onEnter(::isUnlinkedEntry)
                .filter { it.isFile && isMediaByteFile(it) && isUnlinkedEntry(it) }
                .sumOf { it.length() }
            if (mediaBytes > 0L) return mediaBytes
        }
        val direct = parseLocalDirectoryPath(recording.safDocumentUri)
        return if (direct != null &&
            direct.isFile &&
            isMediaByteFile(direct) &&
            isVerifiedPlayableDirectFile(direct, recording, paths, prefs)
        ) {
            direct.length()
        } else {
            0L
        }
    }

    fun hasLocalMediaParts(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = resolveLocalPlayableFiles(recording, paths, prefs).isNotEmpty()

    /**
     * D-24 (Android `resolvePlaybackUris` parity): a capture that started on the NAS and continued into local parts
     * (resumed after a crash/reboot, or a mid-capture storage fallback) plays its NAS part first, then the local
     * parts. Returns the NAS relative path that leads playback when [localFiles] exist and the NAS part on the
     * matching share holds real media, otherwise null. Resumed runs never open a NAS file, so the NAS part is
     * always the earliest one.
     */
    fun leadingNasPartRelativePath(
        recording: Recording,
        localFiles: List<File>,
        smbConfig: SmbDvrConfig,
        sizeProbe: (SmbDvrConfig, String) -> Long? = { cfg, rel -> SmbRecordingStorage.recordingByteSize(cfg, rel) },
    ): String? {
        if (localFiles.isEmpty()) return null
        val rel = recording.smbRelativePath?.takeIf { it.isNotBlank() } ?: return null
        if (!smbConfig.isConfigured || !recording.matchesSmbConfig(smbConfig)) return null
        val bytes = runCatching { sizeProbe(smbConfig, rel) }.getOrNull() ?: 0L
        return rel.takeIf { bytes >= Recording.MIN_VALID_TS_BYTES }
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
        var allDeleted = true
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { direct ->
            if (direct.isFile && isVerifiedDirectMediaFile(direct, recording, paths, prefs)) {
                val deleted = runCatching { direct.delete() }.getOrDefault(false)
                if (!deleted && direct.exists()) {
                    allDeleted = false
                }
            }
        }
        for (dir in candidateRecordingDirs(recording, paths, prefs)) {
            if (dir.isDirectory && isVerifiedPerRecordingDir(dir, recording, paths, prefs)) {
                val deleted = runCatching { deleteRecordingDirectory(dir); true }.getOrDefault(false)
                if (!deleted && dir.exists()) {
                    allDeleted = false
                }
            }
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

    private fun findPlayableHlsPlaylist(dir: File): File? {
        val m3u8 = dir.listFiles { f -> f.isFile && f.extension.equals("m3u8", ignoreCase = true) && isUnlinkedEntry(f) }
            .orEmpty()
            .firstOrNull { f ->
                f.length() > 0L && runCatching { f.readText().contains("#EXTINF") }.getOrDefault(false)
            }
        return m3u8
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
