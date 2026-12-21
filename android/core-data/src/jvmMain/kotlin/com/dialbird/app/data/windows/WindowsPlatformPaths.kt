package com.dialbird.app.data.windows

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Platform
import java.io.File

/**
 * Resolves Dialbird's unvirtualized per-user storage paths on Windows (both packaged MSIX and
 * unpackaged `jpackage`/Gradle runs) so `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe`
 * share the exact same `dialbird.db` WAL file, `prefs.json`, DPAPI secret stores, and recordings.
 *
 * Delegates path resolution to [DesktopPlatformPaths].
 */
class WindowsPlatformPaths private constructor(
    private val delegate: DesktopPlatformPaths,
) {
    val isPackaged: Boolean get() = delegate.isPackaged
    val packageFullName: String? get() = delegate.packageFullName
    val packageFamilyName: String? get() = delegate.packageFamilyName
    val rootDir: File get() = delegate.rootDir

    val databaseFile: File get() = delegate.databaseFile
    val parentalPrefsFile: File get() = delegate.parentalPrefsFile
    val prefsFile: File get() = delegate.prefsFile
    val secretsFile: File get() = delegate.secretsFile
    val tlsKeysFile: File get() = delegate.tlsKeysFile
    val pairedClientsFile: File get() = delegate.pairedClientsFile
    val recordingsDir: File get() = delegate.recordingsDir
    val downloadsDir: File get() = delegate.downloadsDir
    val cacheDir: File get() = delegate.cacheDir
    val backupsDir: File get() = delegate.backupsDir
    val dvrLogsDir: File get() = delegate.dvrLogsDir
    val logsDir: File get() = delegate.logsDir
    val pendingNasRemovalsFile: File get() = delegate.pendingNasRemovalsFile
    val dvrRuntimeConfigFile: File get() = delegate.dvrRuntimeConfigFile

    fun updatePendingNasRemovals(transform: (List<String>) -> List<String>) {
        val file = pendingNasRemovalsFile
        WindowsDpapi.withLockedFile(file) {
            val current = if (file.exists()) file.readLines(Charsets.UTF_8) else emptyList()
            val next = transform(current)
            if (next != current) WindowsDpapi.writeUtf8Atomic(file, next.joinToString("\n"))
        }
    }

    fun asDesktopPaths(): DesktopPlatformPaths = delegate

    fun dvrRecordingDir(recordingId: String): File = delegate.dvrRecordingDir(recordingId)

    fun ensureDirectories(): WindowsPlatformPaths {
        delegate.ensureDirectories()
        return this
    }

    companion object {
        const val PROP_DATA_DIR = DesktopPlatformPaths.PROP_DATA_DIR
        const val ENV_DATA_DIR = DesktopPlatformPaths.ENV_DATA_DIR
        const val PROP_PACKAGE_FAMILY = DesktopPlatformPaths.PROP_PACKAGE_FAMILY

        fun fromDesktopPaths(paths: DesktopPlatformPaths): WindowsPlatformPaths =
            WindowsPlatformPaths(paths)

        fun detect(overrideRootDir: File? = null): WindowsPlatformPaths {
            (overrideRootDir as? DesktopPlatformPaths.PackagedRoot)?.origin?.let { return fromDesktopPaths(it) }
            val hasFamilyProp = !System.getProperty(PROP_PACKAGE_FAMILY).isNullOrBlank()
            val effectiveOs = if (Platform.isWindows() || hasFamilyProp) {
                DesktopOs.WINDOWS
            } else {
                detectDesktopOs()
            }
            return WindowsPlatformPaths(
                DesktopPlatformPaths.detect(
                    overrideRootDir = overrideRootDir,
                    osOverride = effectiveOs,
                ),
            )
        }
    }
}
