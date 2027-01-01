package com.dialbird.app.data.desktop

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale

enum class DesktopOs {
    WINDOWS,
    MACOS,
    LINUX,
}

fun detectDesktopOs(osName: String = System.getProperty("os.name").orEmpty()): DesktopOs {
    val lower = osName.trim().lowercase()
    return when {
        "mac" in lower || "darwin" in lower -> DesktopOs.MACOS
        "win" in lower -> DesktopOs.WINDOWS
        else -> DesktopOs.LINUX
    }
}

/**
 * Cross-OS desktop per-user storage path resolver for Windows, macOS, and Linux.
 * - Windows: `%LOCALAPPDATA%\Packages\<PFN>\LocalState\Dialbird` (MSIX) or `%LOCALAPPDATA%\Dialbird\LocalState\Dialbird`
 * - macOS: `~/Library/Application Support/Dialbird`
 * - Linux: `${XDG_DATA_HOME:-~/.local/share}/Dialbird`
 */
class DesktopPlatformPaths internal constructor(
    val os: DesktopOs,
    val isPackaged: Boolean,
    val packageFullName: String?,
    val packageFamilyName: String?,
    rootDir: File,
    private val defaultUserMediaBaseDir: File? = null,
) {
    // Legacy desktop callers pass the resolved File itself back to WindowsPlatformPaths.detect.
    // Carry its original media selection in-process only. Path text (including an explicit
    // override equal to LocalState) cannot tell us whether the user chose the directory.
    internal class PackagedRoot(root: File, @Transient val origin: DesktopPlatformPaths?) : File(root.path)

    val rootDir: File = if (usesPackagedMediaDefaults) PackagedRoot(rootDir, this) else rootDir

    val databaseFile: File get() = File(rootDir, "dialbird.db")
    val parentalPrefsFile: File get() = File(rootDir, "parental-prefs.json")
    val prefsFile: File get() = File(rootDir, "prefs.json")
    val secretsFile: File
        get() = File(rootDir, if (os == DesktopOs.WINDOWS) "secrets.dpapi.json" else "secrets.vault.json")
    val tlsKeysFile: File
        get() = File(rootDir, if (os == DesktopOs.WINDOWS) "tls-keys.dpapi.json" else "tls-keys.vault.json")
    val pairedClientsFile: File
        get() = File(rootDir, if (os == DesktopOs.WINDOWS) "companion-clients.dpapi.json" else "companion-clients.vault.json")
    // M56: For packaged MSIX installs, default recordings and downloads live under Videos\Dialbird
    // instead of package LocalState so uninstall or Apps > Reset never deletes user media.
    val usesPackagedMediaDefaults: Boolean get() = isPackaged && defaultUserMediaBaseDir != null
    val recordingsDir: File get() = File(defaultUserMediaBaseDir ?: rootDir, "Recordings")
    val downloadsDir: File get() = File(defaultUserMediaBaseDir ?: rootDir, "Downloads")

    // Older MSIX releases saved absolute paths under LocalState. Keep those two directories
    // readable for existing rows without making them destinations or trusting redirected folders.
    fun legacyMediaDirsForPlayback(): List<File> {
        if (!usesPackagedMediaDefaults) return emptyList()
        return listOf(rootDir.resolve("Recordings"), rootDir.resolve("Downloads")).filter { dir ->
            runCatching {
                dir.isDirectory && dir.toPath().toRealPath() == rootDir.toPath().toRealPath().resolve(dir.name)
            }.getOrDefault(false)
        }
    }

    val cacheDir: File get() = File(rootDir, "Cache")
    val backupsDir: File get() = File(rootDir, "Backups")
    val dvrLogsDir: File get() = File(rootDir, "DvrLogs")

    /** Rotating application logs (`desktop-N.log`, `dvr-agent-N.log`); see [DesktopDiagnosticsLogging]. */
    val logsDir: File get() = File(rootDir, "Logs")
    val pendingNasRemovalsFile: File get() = File(rootDir, "pending-nas-removals.json")
    val dvrRuntimeConfigFile: File get() = File(rootDir, "dvr-runtime.json")

    fun dvrRecordingDir(recordingId: String): File {
        require(recordingId.isNotBlank()) { "Recording ID must not be blank" }
        require(recordingId != "." && recordingId != "..") { "Invalid recording ID: $recordingId" }
        require(recordingId.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7F }) {
            "Recording ID contains illegal path or control characters"
        }
        require(!recordingId.contains("..")) { "Recording ID must not contain path traversal sequences" }
        val safeId = recordingId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(safeId.isNotBlank() && safeId != "." && safeId != "..") {
            "Invalid sanitized recording ID"
        }
        val baseName = safeId.substringBefore('.').uppercase(Locale.ROOT)
        require(baseName !in WIN32_RESERVED_DEVICE_NAMES) {
            "Recording ID uses a reserved OS device name: $safeId"
        }
        val basePath = recordingsDir.toPath().normalize()
        val resolvedPath = basePath.resolve(safeId).normalize()
        require(resolvedPath.parent == basePath) { "Recording directory escaped recordings root" }
        return resolvedPath.toFile()
    }

    fun ensureDirectories(): DesktopPlatformPaths {
        listOf(rootDir, recordingsDir, downloadsDir, cacheDir, backupsDir, dvrLogsDir, logsDir).forEach { dir ->
            // WP-03: Never accept a pre-existing regular file as a usable data directory.
            if (dir.exists()) {
                if (!dir.isDirectory) {
                    throw java.io.IOException("Data path exists and is not a directory: ${dir.absolutePath}")
                }
            } else {
                if (!dir.mkdirs() && !dir.isDirectory) {
                    throw java.io.IOException("Failed to create data directory: ${dir.absolutePath}")
                }
            }
            if (supportsPosix && dir.isDirectory && (dir == rootDir || dir == backupsDir || dir == logsDir)) {
                runCatching { Files.setPosixFilePermissions(dir.toPath(), posixOwnerOnlyDirPerms) }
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

        private val SAFE_PACKAGE_FAMILY_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
        private val WIN32_RESERVED_DEVICE_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )
        private val supportsPosix: Boolean by lazy {
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
        }
        private val posixOwnerOnlyDirPerms by lazy {
            PosixFilePermissions.fromString("rwx------")
        }

        internal fun sanitizePackageFamilyName(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (".." in trimmed || !SAFE_PACKAGE_FAMILY_RE.matches(trimmed)) return null
            return trimmed
        }

        const val PROP_DATA_DIR = "dialbird.dataDir"
        const val ENV_DATA_DIR = "DIALBIRD_DATA_DIR"
        const val PROP_PACKAGE_FAMILY = "dialbird.packageFamilyName"

        // A portable app or Gradle worker can inherit an unrelated launcher's MSIX identity.
        // Only our package (windows/packaging/AppxManifest.xml) owns Dialbird's LocalState.
        internal fun dialbirdPackageIdentity(raw: String?): String? = raw?.takeIf {
            it.substringBefore('_').equals("Dialbird.DialbirdDesktop", ignoreCase = true) &&
                it.substringAfter('_', "").isNotBlank()
        }

        /** WP-02: ASCII-safe UTF-8 Base64 encoding for passing Unicode data paths across Windows argv. */
        fun encodeDataDirArgBase64(path: String): String =
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))

        fun decodeDataDirArgBase64(encoded: String): String? = runCatching {
            String(java.util.Base64.getUrlDecoder().decode(encoded.trim()), Charsets.UTF_8)
                .trim()
                .takeIf { it.isNotEmpty() }
        }.getOrNull()

        /** Rejects Windows ANSI-mangled paths containing replacement '?' characters. */
        fun isValidCliDataDirArg(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || '\u0000' in trimmed) return false
            if (Platform.isWindows() && '?' in trimmed) return false
            return true
        }

        fun detect(
            overrideRootDir: File? = null,
            osOverride: DesktopOs? = null,
            homeDirOverride: File? = null,
            envOverride: Map<String, String>? = null,
            useDataDirOverrides: Boolean = true,
        ): DesktopPlatformPaths {
            val os = osOverride ?: detectDesktopOs()
            val env: (String) -> String? = { k -> envOverride?.get(k) ?: System.getenv(k) }
            val homeDir = homeDirOverride ?: File(System.getProperty("user.home"))

            val fullName = if (os == DesktopOs.WINDOWS) {
                dialbirdPackageIdentity(
                    queryPackageString { k32, lenRef, buf -> k32.GetCurrentPackageFullName(lenRef, buf) },
                )
            } else {
                null
            }
            val familyName = if (os == DesktopOs.WINDOWS) {
                sanitizePackageFamilyName(
                    dialbirdPackageIdentity(
                        queryPackageString { k32, lenRef, buf -> k32.GetCurrentPackageFamilyName(lenRef, buf) },
                    ) ?: System.getProperty(PROP_PACKAGE_FAMILY),
                )
            } else {
                null
            }
            val packaged = fullName != null

            val explicitDir = if (!useDataDirOverrides) null else overrideRootDir
                ?: System.getProperty(PROP_DATA_DIR)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                ?: env(ENV_DATA_DIR)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)

            val resolvedRoot = when {
                explicitDir != null -> explicitDir
                os == DesktopOs.WINDOWS -> {
                    val localAppData = env("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                        ?: File(homeDir, "AppData/Local")
                    if (familyName != null) {
                        localAppData.resolve("Packages").resolve(familyName).resolve("LocalState").resolve("Dialbird")
                    } else {
                        localAppData.resolve("Dialbird").resolve("LocalState").resolve("Dialbird")
                    }
                }
                os == DesktopOs.MACOS -> {
                    homeDir.resolve("Library").resolve("Application Support").resolve("Dialbird")
                }
                else -> {
                    val xdgDataHome = env("XDG_DATA_HOME")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                    val base = if (xdgDataHome != null && xdgDataHome.isAbsolute) xdgDataHome else homeDir.resolve(".local/share")
                    base.resolve("Dialbird")
                }
            }

            val userMediaBase = if (explicitDir == null && os == DesktopOs.WINDOWS && (packaged || familyName != null)) {
                resolveWindowsVideosDialbirdDir(homeDir, env)
            } else {
                null
            }

            return DesktopPlatformPaths(
                os = os,
                isPackaged = packaged,
                packageFullName = fullName,
                packageFamilyName = familyName,
                rootDir = resolvedRoot.absoluteFile,
                defaultUserMediaBaseDir = userMediaBase?.absoluteFile,
            )
        }

        internal fun resolveWindowsVideosDialbirdDir(
            homeDir: File,
            env: (String) -> String?,
            isPackagedForTest: Boolean = false,
        ): File {
            val userProfile = env("USERPROFILE")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File) ?: homeDir
            val videosDir = if (!isPackagedForTest && Platform.isWindows()) {
                queryKnownVideosFolder() ?: userProfile.resolve("Videos")
            } else {
                userProfile.resolve("Videos")
            }
            return videosDir.resolve("Dialbird")
        }

        private interface Shell32Videos : StdCallLibrary {
            fun SHGetKnownFolderPath(
                rfid: com.sun.jna.platform.win32.Guid.GUID,
                dwFlags: Int,
                hToken: com.sun.jna.Pointer?,
                ppszPath: com.sun.jna.ptr.PointerByReference,
            ): Int

            companion object {
                val FOLDERID_VIDEOS = com.sun.jna.platform.win32.Guid.GUID("{18989B1D-99B5-455B-841C-AB7C74E4DDFC}")
                val INSTANCE: Shell32Videos? by lazy {
                    if (!Platform.isWindows()) null
                    else runCatching {
                        Native.load("shell32", Shell32Videos::class.java, W32APIOptions.UNICODE_OPTIONS)
                    }.getOrNull()
                }
            }
        }

        private fun queryKnownVideosFolder(): File? = runCatching {
            val shell = Shell32Videos.INSTANCE ?: return null
            val outPtr = com.sun.jna.ptr.PointerByReference()
            val hr = shell.SHGetKnownFolderPath(Shell32Videos.FOLDERID_VIDEOS, 0, null, outPtr)
            val ptr = outPtr.value
            try {
                if (hr == 0 && ptr != null) {
                    val path = ptr.getWideString(0).trim()
                    if (path.isNotEmpty()) File(path) else null
                } else {
                    null
                }
            } finally {
                if (ptr != null) {
                    runCatching { com.sun.jna.platform.win32.Ole32.INSTANCE.CoTaskMemFree(ptr) }
                }
            }
        }.getOrNull()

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
