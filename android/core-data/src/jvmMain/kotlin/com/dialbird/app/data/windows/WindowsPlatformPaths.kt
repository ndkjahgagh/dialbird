package com.dialbird.app.data.windows

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.File

/**
 * Resolves Dialbird's unvirtualized per-user storage paths on Windows (both packaged MSIX and
 * unpackaged `jpackage`/Gradle runs) so `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe`
 * share the exact same `dialbird.db` WAL file, `prefs.json`, DPAPI secret stores, and recordings.
 */
class WindowsPlatformPaths private constructor(
    val isPackaged: Boolean,
    val packageFullName: String?,
    val packageFamilyName: String?,
    val rootDir: File,
) {
    val databaseFile: File get() = File(rootDir, "dialbird.db")
    val prefsFile: File get() = File(rootDir, "prefs.json")
    val secretsFile: File get() = File(rootDir, "secrets.dpapi.json")
    val tlsKeysFile: File get() = File(rootDir, "tls-keys.dpapi.json")
    val pairedClientsFile: File get() = File(rootDir, "companion-clients.dpapi.json")
    val recordingsDir: File get() = File(rootDir, "Recordings")
    val cacheDir: File get() = File(rootDir, "Cache")
    val backupsDir: File get() = File(rootDir, "Backups")
    val dvrLogsDir: File get() = File(rootDir, "DvrLogs")
    val pendingNasRemovalsFile: File get() = File(rootDir, "pending-nas-removals.json")
    val dvrRuntimeConfigFile: File get() = File(rootDir, "dvr-runtime.json")

    fun dvrRecordingDir(recordingId: String): File {
        val safeId = recordingId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(recordingsDir, safeId)
    }

    fun ensureDirectories(): WindowsPlatformPaths {
        listOf(rootDir, recordingsDir, cacheDir, backupsDir, dvrLogsDir).forEach { dir ->
            if (!dir.exists()) {
                dir.mkdirs()
            }
        }
        return this
    }

    private interface AppModelKernel32 : StdCallLibrary {
        fun GetCurrentPackageFullName(packageFullNameLength: IntByReference, packageFullName: CharArray?): Int
        fun GetCurrentPackageFamilyName(packageFamilyNameLength: IntByReference, packageFamilyName: CharArray?): Int

        companion object {
            val INSTANCE: AppModelKernel32? by lazy {
                if (!Platform.isWindows()) null
                else runCatching {
                    Native.load("kernel32", AppModelKernel32::class.java, W32APIOptions.UNICODE_OPTIONS)
                }.getOrNull()
            }
        }
    }

    companion object {
        private const val ERROR_SUCCESS = 0
        private const val ERROR_INSUFFICIENT_BUFFER = 122
        private const val APPMODEL_ERROR_NO_PACKAGE = 15700

        const val PROP_DATA_DIR = "dialbird.dataDir"
        const val ENV_DATA_DIR = "DIALBIRD_DATA_DIR"
        const val PROP_PACKAGE_FAMILY = "dialbird.packageFamilyName"

        fun detect(overrideRootDir: File? = null): WindowsPlatformPaths {
            val fullName = queryPackageString { k32, lenRef, buf ->
                k32.GetCurrentPackageFullName(lenRef, buf)
            }
            val familyName = queryPackageString { k32, lenRef, buf ->
                k32.GetCurrentPackageFamilyName(lenRef, buf)
            } ?: System.getProperty(PROP_PACKAGE_FAMILY)?.trim()?.takeIf { it.isNotEmpty() }
            val packaged = fullName != null

            val explicitDir = overrideRootDir
                ?: System.getProperty(PROP_DATA_DIR)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                ?: System.getenv(ENV_DATA_DIR)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)

            val resolvedRoot = when {
                explicitDir != null -> explicitDir
                familyName != null -> resolveLocalAppDataBase()
                    .resolve("Packages")
                    .resolve(familyName)
                    .resolve("LocalState")
                    .resolve("Dialbird")
                Platform.isWindows() -> resolveLocalAppDataBase()
                    .resolve("Dialbird")
                    .resolve("LocalState")
                    .resolve("Dialbird")
                else -> File(System.getProperty("user.home"), ".local/share/Dialbird")
            }

            return WindowsPlatformPaths(
                isPackaged = packaged,
                packageFullName = fullName,
                packageFamilyName = familyName,
                rootDir = resolvedRoot.absoluteFile,
            )
        }

        private fun resolveLocalAppDataBase(): File {
            val localAppData = System.getenv("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
            return if (localAppData != null) {
                File(localAppData)
            } else {
                File(System.getProperty("user.home"), "AppData/Local")
            }
        }

        private fun queryPackageString(
            call: (AppModelKernel32, IntByReference, CharArray?) -> Int,
        ): String? {
            val k32 = AppModelKernel32.INSTANCE ?: return null
            val lenRef = IntByReference(0)
            val firstStatus = call(k32, lenRef, null)
            if (firstStatus == APPMODEL_ERROR_NO_PACKAGE || (firstStatus != ERROR_INSUFFICIENT_BUFFER && firstStatus != ERROR_SUCCESS)) {
                return null
            }
            val length = lenRef.value
            if (length <= 1) return null
            val buf = CharArray(length)
            val secondStatus = call(k32, lenRef, buf)
            if (secondStatus != ERROR_SUCCESS) return null
            return Native.toString(buf).trim().takeIf { it.isNotEmpty() }
        }
    }
}
