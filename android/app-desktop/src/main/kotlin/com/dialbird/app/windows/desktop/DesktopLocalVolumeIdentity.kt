package com.dialbird.app.windows.desktop

import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.windows.desktop.player.MpvSlotSecurity
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Durable desktop storage volume identification distinct from mutable Windows drive letters (G01).
 *
 * - On Windows: prefers the Win32 volume GUID (`GetVolumeNameForVolumeMountPointW`) and falls
 *   back to the volume serial number (`GetVolumeInformationW` / NIO `volume:vsn`), so moving a USB
 *   drive from `E:\` to `F:\` preserves the same [VolumeIdentity.volumeId].
 * - On POSIX (Linux/macOS): prefers `/dev/disk/by-uuid` resolution for the backing device of
 *   `Files.getFileStore`, falling back to `<fsType>:<deviceName>`.
 */
object DesktopLocalVolumeIdentity {

    data class VolumeIdentity(
        val volumeId: String,
        val displayLabel: String,
        val fileSystemType: String,
        val isRemovableOrExternal: Boolean,
    )

    private const val DRIVE_REMOVABLE = 2
    private const val DRIVE_REMOTE = 4
    private const val DRIVE_CDROM = 5

    private interface Kernel32VolumeApi : StdCallLibrary {
        fun GetVolumePathNameW(
            lpszFileName: WString,
            lpszVolumePathName: CharArray,
            cchBufferLength: Int,
        ): Boolean

        fun GetVolumeNameForVolumeMountPointW(
            lpszVolumeMountPoint: WString,
            lpszVolumeName: CharArray,
            cchBufferLength: Int,
        ): Boolean

        fun GetVolumeInformationW(
            lpRootPathName: WString,
            lpVolumeNameBuffer: CharArray,
            nVolumeNameSize: Int,
            lpVolumeSerialNumber: IntByReference,
            lpMaximumComponentLength: IntByReference,
            lpFileSystemFlags: IntByReference,
            lpFileSystemNameBuffer: CharArray,
            nFileSystemNameSize: Int,
        ): Boolean

        fun GetDriveTypeW(lpRootPathName: WString): Int

        companion object {
            val INSTANCE: Kernel32VolumeApi? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("kernel32", Kernel32VolumeApi::class.java) }.getOrNull()
            }
        }
    }

    private val WINDOWS_VOLUME_GUID_RE =
        Regex("""volume\{([0-9a-fA-F-]+)\}""", RegexOption.IGNORE_CASE)

    /**
     * Builds a durable Windows volume identifier independent of the mounted drive letter.
     * Prefers the stable volume GUID when available, falling back to the 32-bit volume serial number.
     */
    internal fun formatWindowsVolumeId(volumeGuid: String?, volumeSerialNumber: Int?): String? {
        val rawGuid = volumeGuid?.trim()?.takeIf { it.isNotEmpty() }
        if (rawGuid != null) {
            val match = WINDOWS_VOLUME_GUID_RE.find(rawGuid)
            if (match != null) {
                return "win-vol:${match.groupValues[1].lowercase(Locale.ROOT)}"
            }
        }
        val vsn = volumeSerialNumber?.takeIf { it != 0 } ?: return null
        return String.format(Locale.US, "win-vsn:%08x", vsn)
    }

    internal fun formatPosixVolumeId(
        uuid: String?,
        fileSystemType: String?,
        storeName: String?,
    ): String? {
        val cleanUuid = uuid?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (cleanUuid != null) return "posix-uuid:$cleanUuid"
        val cleanName = storeName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanFs = fileSystemType?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "fs" }
        return "posix-store:$cleanFs:$cleanName"
    }

    fun resolveVolumeIdentity(path: File): VolumeIdentity? {
        val anchor = findExistingAncestor(path) ?: return null
        return if (Platform.isWindows()) {
            resolveWindowsVolumeIdentity(anchor)
        } else {
            resolvePosixVolumeIdentity(anchor)
        }
    }

    private fun findExistingAncestor(file: File): File? {
        var cur: File? = runCatching { file.absoluteFile }.getOrNull() ?: return null
        while (cur != null) {
            if (cur.exists()) return runCatching { cur.canonicalFile }.getOrDefault(cur)
            cur = cur.parentFile
        }
        return null
    }

    private fun resolveWindowsVolumeIdentity(anchor: File): VolumeIdentity? {
        val k32 = Kernel32VolumeApi.INSTANCE
        val targetPath = anchor.path
        if (k32 != null) {
            val mountBuf = CharArray(512)
            val mountPoint = if (k32.GetVolumePathNameW(WString(targetPath), mountBuf, mountBuf.size)) {
                nullTerminated(mountBuf).takeIf { it.isNotEmpty() }
            } else {
                null
            } ?: windowsRootFallback(targetPath)
            if (mountPoint != null) {
                val mountWithSlash = if (mountPoint.endsWith("\\")) mountPoint else "$mountPoint\\"
                val guidBuf = CharArray(128)
                val guid = if (k32.GetVolumeNameForVolumeMountPointW(WString(mountWithSlash), guidBuf, guidBuf.size)) {
                    nullTerminated(guidBuf).takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                val labelBuf = CharArray(256)
                val fsBuf = CharArray(128)
                val serialRef = IntByReference(0)
                val maxCompRef = IntByReference(0)
                val flagsRef = IntByReference(0)
                val gotInfo = k32.GetVolumeInformationW(
                    WString(mountWithSlash),
                    labelBuf,
                    labelBuf.size,
                    serialRef,
                    maxCompRef,
                    flagsRef,
                    fsBuf,
                    fsBuf.size,
                )
                val volumeId = formatWindowsVolumeId(
                    volumeGuid = guid,
                    volumeSerialNumber = if (gotInfo) serialRef.value else null,
                )
                if (volumeId != null) {
                    val driveType = runCatching { k32.GetDriveTypeW(WString(mountWithSlash)) }.getOrDefault(0)
                    val isExternal = driveType == DRIVE_REMOVABLE ||
                        driveType == DRIVE_REMOTE ||
                        driveType == DRIVE_CDROM
                    return VolumeIdentity(
                        volumeId = volumeId,
                        displayLabel = if (gotInfo) nullTerminated(labelBuf) else "",
                        fileSystemType = if (gotInfo) nullTerminated(fsBuf) else "",
                        isRemovableOrExternal = isExternal,
                    )
                }
            }
        }
        // Java NIO fallback (still independent of drive letter via volume:vsn)
        return runCatching {
            val store = Files.getFileStore(anchor.toPath())
            val vsn = (runCatching { store.getAttribute("volume:vsn") }.getOrNull() as? Number)?.toInt()
            val volumeId = formatWindowsVolumeId(volumeGuid = null, volumeSerialNumber = vsn)
                ?: return@runCatching null
            VolumeIdentity(
                volumeId = volumeId,
                displayLabel = store.name().orEmpty(),
                fileSystemType = store.type().orEmpty(),
                isRemovableOrExternal = (runCatching { store.getAttribute("volume:isRemovable") }.getOrNull() as? Boolean) == true,
            )
        }.getOrNull()
    }

    private fun resolvePosixVolumeIdentity(anchor: File): VolumeIdentity? = runCatching {
        val store = Files.getFileStore(anchor.toPath())
        val storeName = store.name().orEmpty()
        val fsType = store.type().orEmpty()
        val uuid = if (Platform.isLinux()) resolveLinuxDiskUuid(storeName) else null
        val volumeId = formatPosixVolumeId(uuid = uuid, fileSystemType = fsType, storeName = storeName)
            ?: return@runCatching null
        val isExternal = fsType.equals("nfs", ignoreCase = true) ||
            fsType.equals("nfs4", ignoreCase = true) ||
            fsType.equals("cifs", ignoreCase = true) ||
            fsType.equals("smb3", ignoreCase = true) ||
            fsType.equals("exfat", ignoreCase = true) ||
            fsType.equals("vfat", ignoreCase = true) ||
            anchor.path.startsWith("/Volumes/") ||
            anchor.path.startsWith("/media/") ||
            anchor.path.startsWith("/run/media/")
        VolumeIdentity(
            volumeId = volumeId,
            displayLabel = storeName,
            fileSystemType = fsType,
            isRemovableOrExternal = isExternal,
        )
    }.getOrNull()

    private fun resolveLinuxDiskUuid(devicePath: String): String? {
        if (!devicePath.startsWith("/dev/")) return null
        val targetReal = runCatching { Path.of(devicePath).toRealPath() }.getOrNull() ?: return null
        val byUuidDir = File("/dev/disk/by-uuid")
        val entries = byUuidDir.listFiles() ?: return null
        for (entry in entries) {
            val resolved = runCatching { entry.toPath().toRealPath() }.getOrNull() ?: continue
            if (resolved == targetReal) return entry.name
        }
        return null
    }

    private fun windowsRootFallback(path: String): String? {
        if (path.length >= 2 && path[1] == ':') {
            return "${path[0].uppercaseChar()}:\\"
        }
        return null
    }

    private fun nullTerminated(chars: CharArray): String {
        val zeroIdx = chars.indexOf('\u0000')
        return if (zeroIdx >= 0) String(chars, 0, zeroIdx) else String(chars)
    }
}

/**
 * Thread-safe desktop allowlist of user-authorized Local Media roots and explicitly opened single
 * files wired into [com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine] via
 * `extraAllowedLocalRootsProvider` (G01).
 *
 * Security invariants:
 * - Only `STATUS_GRANTED` [LocalMediaRootEntity] entries are active; `DISCONNECTED` and `REVOKED`
 *   entries are excluded.
 * - `SCOPE_SINGLE_FILE` grants authorize ONLY that exact canonical file (never its parent folder
 *   or sibling files).
 * - Remote playlists and servers never populate this registry.
 */
class DesktopLocalMediaAccessRegistry {
    @Volatile
    private var persistedRoots: List<File> = emptyList()
    @Volatile
    private var persistedRootStates: Map<String, LocalMediaRootEntity> = emptyMap()
    private val hasLoadedPersistedRoots = AtomicBoolean(false)
    private val transientSingleFiles = ConcurrentHashMap<String, File>()

    fun updateFromEntities(entities: List<LocalMediaRootEntity>) {
        val next = LinkedHashMap<String, File>()
        val states = LinkedHashMap<String, LocalMediaRootEntity>(entities.size)
        for (entity in entities) {
            val resolved = resolveLocalFile(entity.platformAccessRef) ?: continue
            states[resolved.path] = entity
            if (entity.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED) {
                if (entity.scope == LocalMediaRootEntity.SCOPE_SINGLE_FILE) {
                    transientSingleFiles.remove(resolved.path)
                }
                continue
            }
            val accepted = when (entity.scope) {
                LocalMediaRootEntity.SCOPE_SINGLE_FILE -> resolved.isFile
                LocalMediaRootEntity.SCOPE_DIRECTORY -> resolved.isDirectory
                else -> false
            }
            if (accepted) {
                next[resolved.path] = resolved
            }
        }
        persistedRootStates = states
        persistedRoots = next.values.toList()
        hasLoadedPersistedRoots.set(true)
    }

    fun clearPersistedRoots() {
        persistedRoots = emptyList()
        persistedRootStates = emptyMap()
        hasLoadedPersistedRoots.set(false)
    }

    fun persistedRootStateFor(file: File): LocalMediaRootEntity? {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        return persistedRootStates[canonical.path]
    }

    fun hasLoadedPersistedRoots(): Boolean = hasLoadedPersistedRoots.get()

    fun isAuthorizedTransientSingleFile(file: File): Boolean {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
        return transientSingleFiles.containsKey(canonical.path)
    }

    fun authorizeSingleFile(file: File): File? {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (!canonical.isFile) return null
        transientSingleFiles[canonical.path] = canonical
        return canonical
    }

    fun revokeSingleFile(file: File) {
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return
        transientSingleFiles.remove(canonical.path)
    }

    fun clearTransientFiles() {
        transientSingleFiles.clear()
    }

    fun allowedLocalRoots(): List<File> {
        val persisted = persistedRoots
        val transient = transientSingleFiles.values
        if (transient.isEmpty()) return persisted
        val merged = LinkedHashMap<String, File>(persisted.size + transient.size)
        for (f in persisted) merged[f.path] = f
        for (f in transient) merged[f.path] = f
        return merged.values.toList()
    }

    fun isAuthorizedLocalFile(rawUrlOrPath: String): Boolean =
        MpvSlotSecurity.isVerifiedLocalFile(
            rawUrl = rawUrlOrPath,
            allowedRoots = allowedLocalRoots(),
            isConfiguredLanSmbHost = { false },
        )

    companion object {
        /** Detects symlinks AND Windows NTFS directory junctions (reparse points). */
        internal fun isUnlinkedEntry(file: File): Boolean = runCatching {
            val path = file.toPath().toAbsolutePath()
            val parentReal = path.parent?.toRealPath() ?: return@runCatching false
            !Files.isSymbolicLink(path) && path.toRealPath() == parentReal.resolve(path.fileName)
        }.getOrDefault(false)

        internal fun resolveLocalFile(uriOrPath: String): File? {
            val trimmed = uriOrPath.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
            val candidate = if (trimmed.startsWith("file:", ignoreCase = true)) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                if (!uri.scheme.equals("file", ignoreCase = true) ||
                    uri.rawQuery != null ||
                    uri.rawFragment != null ||
                    !uri.isAbsolute ||
                    uri.isOpaque
                ) {
                    return null
                }
                val auth = uri.authority
                if (!auth.isNullOrEmpty() && !auth.equals("localhost", ignoreCase = true)) {
                    return null
                }
                val normalizedUri = if (auth.isNullOrEmpty()) uri else runCatching {
                    URI("file", null, uri.path, null)
                }.getOrNull() ?: return null
                runCatching { File(normalizedUri) }.getOrNull() ?: return null
            } else if (trimmed.contains("://")) {
                return null
            } else {
                // Reject NTFS alternate data streams (any ':' outside a Windows drive prefix like C:\).
                val isDrivePrefix = trimmed.length >= 2 && trimmed[0].isLetter() && trimmed[1] == ':'
                if (if (isDrivePrefix) trimmed.indexOf(':', 2) >= 0 else ':' in trimmed) {
                    return null
                }
                File(trimmed)
            }
            return runCatching { candidate.canonicalFile }.getOrNull()
        }
    }
}
