package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import java.io.File
import java.net.URI

/**
 * Shared Windows local DVR filesystem resolution + SMB/local media discovery helpers used by both
 * `:dvr-agent` (`WindowsDvrExecutor`, `LanDvrCompanionServer`) and `:app-desktop` (`WindowsRecordingScheduler`).
 */
object WindowsRecordingStorage {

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

    fun resolveRecordingDir(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): File {
        val root = resolveConfiguredRootDir(paths, prefs)
        val safeId = recording.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(root, safeId)
    }

    fun candidateRecordingDirs(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): List<File> {
        val candidates = LinkedHashSet<File>()
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { uriTarget ->
            if (uriTarget.isDirectory) candidates.add(uriTarget)
            else uriTarget.parentFile?.let { candidates.add(it) }
        }
        candidates.add(resolveRecordingDir(recording, paths, prefs))
        candidates.add(paths.dvrRecordingDir(recording.id))
        return candidates.toList()
    }

    fun resolveLocalPlayableFiles(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): List<File> {
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { direct ->
            if (direct.isFile && isPlayableMediaFile(direct)) {
                return listOf(direct)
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
        if (!dir.isDirectory) return emptyList()
        val sessions = dir.listFiles { f -> f.isDirectory && f.name.startsWith("session-") }
            .orEmpty()
            .sortedWith(naturalFileComparator)
        val ordered = ArrayList<File>()
        if (sessions.isNotEmpty()) {
            for (session in sessions) {
                val playlist = findPlayableHlsPlaylist(session)
                if (playlist != null) {
                    ordered.add(playlist)
                } else {
                    ordered.addAll(
                        session.listFiles { f -> f.isFile && isPlayableTsPart(f) }
                            .orEmpty()
                            .sortedWith(naturalFileComparator),
                    )
                }
            }
        }
        val topPlaylist = findPlayableHlsPlaylist(dir)
        if (topPlaylist != null) {
            ordered.add(topPlaylist)
        } else {
            ordered.addAll(
                dir.listFiles { f -> f.isFile && isPlayableTsPart(f) }
                    .orEmpty()
                    .sortedWith(naturalFileComparator),
            )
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
            val tsBytes = dir.walkTopDown()
                .filter { it.isFile && it.extension.equals("ts", ignoreCase = true) }
                .sumOf { it.length() }
            if (tsBytes > 0L) return tsBytes
        }
        val direct = parseLocalDirectoryPath(recording.safDocumentUri)
        return if (direct != null && direct.isFile) direct.length() else 0L
    }

    fun hasLocalMediaParts(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ): Boolean = resolveLocalPlayableFiles(recording, paths, prefs).isNotEmpty()

    fun isChasePlayReady(
        recording: Recording,
        paths: WindowsPlatformPaths,
        smbConfig: SmbDvrConfig,
        prefs: PreferencesStore,
    ): Boolean {
        val localReady = localMediaBytes(recording, paths, prefs) >= Recording.CHASE_PLAY_MIN_BYTES
        if (localReady) return true
        val rel = recording.smbRelativePath?.takeIf { it.isNotBlank() } ?: return false
        if (!smbConfig.isConfigured) return false
        val remoteBytes = runCatching { SmbRecordingStorage.recordingByteSize(smbConfig, rel) }.getOrNull() ?: 0L
        return remoteBytes >= Recording.CHASE_PLAY_MIN_BYTES
    }

    fun deleteLocalMedia(
        recording: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
    ) {
        parseLocalDirectoryPath(recording.safDocumentUri)?.let { direct ->
            if (direct.isFile) {
                runCatching { direct.delete() }
            }
        }
        for (dir in candidateRecordingDirs(recording, paths, prefs)) {
            if (dir.isDirectory && dir.canonicalPath != paths.recordingsDir.canonicalPath) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    fun buildSafeSmbFileName(recording: Recording): String {
        val base = SmbRecordingStorage.sanitizeAsciiFileComponent(recording.title, 64, "recording")
        val shortId = SmbRecordingStorage.sanitizeAsciiFileComponent(recording.id.take(12), 12, "rec")
        return "${base}_${shortId}.ts"
    }

    private fun findPlayableHlsPlaylist(dir: File): File? {
        val m3u8 = dir.listFiles { f -> f.isFile && f.extension.equals("m3u8", ignoreCase = true) }
            .orEmpty()
            .firstOrNull { f ->
                f.length() > 0L && runCatching { f.readText().contains("#EXTINF") }.getOrDefault(false)
            }
        return m3u8
    }

    private fun isPlayableTsPart(file: File): Boolean =
        file.extension.equals("ts", ignoreCase = true) &&
            !file.name.startsWith("seg_", ignoreCase = true) &&
            file.length() >= Recording.MIN_VALID_TS_BYTES

    private fun isPlayableMediaFile(file: File): Boolean = when {
        file.extension.equals("ts", ignoreCase = true) -> file.length() >= Recording.MIN_VALID_TS_BYTES
        file.extension.equals("m3u8", ignoreCase = true) -> file.length() > 0L
        else -> false
    }

    private val naturalFileComparator = Comparator<File> { a, b ->
        val na = Regex("(\\d+)").findAll(a.name).lastOrNull()?.value?.toLongOrNull()
        val nb = Regex("(\\d+)").findAll(b.name).lastOrNull()?.value?.toLongOrNull()
        if (na != null && nb != null && na != nb) na.compareTo(nb)
        else a.name.compareTo(b.name, ignoreCase = true)
    }
}
