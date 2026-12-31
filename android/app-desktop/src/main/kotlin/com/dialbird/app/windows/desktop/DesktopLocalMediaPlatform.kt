package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.localmedia.LocalMediaFingerprinter
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.PickedLocalMediaRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

/**
 * Production Desktop [LocalMediaPlatform] implementing strictly read-only access to user-chosen
 * local folders and single files via `java.nio.file`, durable drive-letter-independent volume
 * identity via [DesktopLocalVolumeIdentity], bounded head+tail SHA-256 fingerprinting via
 * [LocalMediaFingerprinter], and allowlist synchronization with [DesktopLocalMediaAccessRegistry]
 * so [com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine] can open granted local media (G01).
 */
class DesktopLocalMediaPlatform(
    private val prefs: PreferencesStore,
    private val accessRegistry: DesktopLocalMediaAccessRegistry,
    private val dbProvider: (() -> DialbirdDatabase)? = null,
    override val supportsFolderPicker: Boolean = true,
    override val supportsSingleFilePicker: Boolean = true,
    private val folderPicker: (() -> File?)? = null,
    private val singleFilePicker: (() -> File?)? = null,
    private val volumeIdentityResolver: (File) -> DesktopLocalVolumeIdentity.VolumeIdentity? =
        DesktopLocalVolumeIdentity::resolveVolumeIdentity,
    deviceIdOverride: String? = null,
) : LocalMediaPlatform {

    override val platformFs: LocalMediaPlatformFs = DesktopLocalMediaPlatformFs(
        deviceId = deviceIdOverride?.takeIf { it.isNotBlank() } ?: resolveOrCreateDesktopDeviceId(prefs),
        accessRegistry = accessRegistry,
        dbProvider = dbProvider,
        volumeIdentityResolver = volumeIdentityResolver,
    )

    override suspend fun pickFolder(): PickedLocalMediaRef? {
        val picker = folderPicker ?: return null
        val picked = withContext(Dispatchers.IO) { runCatching { picker() }.getOrNull() } ?: return null
        val canonical = runCatching { picked.canonicalFile }.getOrNull() ?: return null
        if (!canonical.isDirectory || !canonical.canRead()) return null
        return PickedLocalMediaRef(
            platformAccessRef = canonical.absolutePath,
            displayName = canonical.name.ifBlank { canonical.absolutePath },
        )
    }

    override suspend fun pickSingleFile(): PickedLocalMediaRef? {
        val picker = singleFilePicker ?: return null
        val picked = withContext(Dispatchers.IO) { runCatching { picker() }.getOrNull() } ?: return null
        val canonical = accessRegistry.authorizeSingleFile(picked) ?: return null
        if (!canonical.isFile || !canonical.canRead()) return null
        return PickedLocalMediaRef(
            platformAccessRef = canonical.absolutePath,
            displayName = canonical.name.ifBlank { canonical.absolutePath },
        )
    }

    internal class DesktopLocalMediaPlatformFs(
        override val deviceId: String,
        private val accessRegistry: DesktopLocalMediaAccessRegistry,
        private val dbProvider: (() -> DialbirdDatabase)?,
        private val volumeIdentityResolver: (File) -> DesktopLocalVolumeIdentity.VolumeIdentity?,
    ) : LocalMediaPlatformFs {

        override suspend fun probeRoot(
            platformAccessRef: String,
            scope: LocalRootScope,
        ): LocalRootProbeResult {
            val resolved = resolveLocalFile(platformAccessRef)
                ?: return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            if (!resolved.exists() || !resolved.canRead()) {
                return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            }
            val matchesScope = when (scope) {
                LocalRootScope.DIRECTORY -> resolved.isDirectory
                LocalRootScope.SINGLE_FILE -> resolved.isFile
            }
            if (!matchesScope) {
                return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            }
            val volumeId = runCatching { volumeIdentityResolver(resolved)?.volumeId.orEmpty() }.getOrDefault("")
            if (scope == LocalRootScope.SINGLE_FILE) {
                accessRegistry.authorizeSingleFile(resolved)
            }
            return LocalRootProbeResult(
                permissionStatus = LocalPermissionStatus.GRANTED,
                volumeId = volumeId,
                displayName = resolved.name.ifBlank { resolved.path },
            )
        }

        override suspend fun enumerateDirectoryBatches(
            platformAccessRef: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            val rootDir = resolveLocalFile(platformAccessRef) ?: return
            if (!rootDir.isDirectory || !rootDir.canRead()) return
            val step = batchSize.coerceIn(1, MAX_BATCH_SIZE)
            val rootPath = rootDir.toPath().normalize()
            val queue = ArrayDeque<Pair<File, Int>>()
            val visitedCanonicalDirs = HashSet<String>()
            queue.add(rootDir to 0)
            visitedCanonicalDirs.add(rootDir.path)
            val batch = ArrayList<LocalMediaFsEntry>(step)

            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (dir, depth) = queue.removeFirst()
                if (depth > MAX_WALK_DEPTH) continue
                val children = try {
                    Files.newDirectoryStream(dir.toPath()).use { stream ->
                        stream.map { it.toFile() }.sortedBy { it.name.lowercase(Locale.ROOT) }
                    }
                } catch (err: Throwable) {
                    val rel = relativizeSafe(rootPath, dir)
                    batch.add(
                        LocalMediaFsEntry(
                            relativePath = rel,
                            fileName = dir.name,
                            isDirectory = true,
                            accessible = false,
                            inaccessibleReason = err.message ?: "Unreadable directory",
                        ),
                    )
                    if (batch.size >= step) {
                        onBatch(batch.toList())
                        batch.clear()
                    }
                    continue
                }
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val childPath = child.toPath()
                    if (Files.isSymbolicLink(childPath)) continue
                    val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                    val childNormPath = childCanonical.toPath().normalize()
                    // Reject junction / reparse-point escapes outside the granted directory root.
                    if (!childNormPath.startsWith(rootPath) || childNormPath == rootPath) continue
                    val relPath = relativizeSafe(rootPath, childCanonical)
                    if (relPath.isEmpty()) continue
                    if (childCanonical.isDirectory) {
                        if (!childCanonical.canRead()) {
                            batch.add(
                                LocalMediaFsEntry(
                                    relativePath = relPath,
                                    fileName = childCanonical.name,
                                    isDirectory = true,
                                    accessible = false,
                                    inaccessibleReason = "Directory is not readable",
                                ),
                            )
                        } else if (visitedCanonicalDirs.add(childCanonical.path)) {
                            queue.add(childCanonical to (depth + 1))
                        }
                    } else if (childCanonical.isFile) {
                        val readable = childCanonical.canRead()
                        batch.add(
                            LocalMediaFsEntry(
                                providerFileId = "",
                                relativePath = relPath,
                                fileName = childCanonical.name,
                                isDirectory = false,
                                sizeBytes = if (readable) childCanonical.length().coerceAtLeast(0L) else 0L,
                                modifiedEpochMs = if (readable) childCanonical.lastModified().coerceAtLeast(0L) else 0L,
                                mimeType = guessMimeType(childCanonical.name),
                                accessible = readable,
                                inaccessibleReason = if (readable) "" else "File is not readable",
                            ),
                        )
                    }
                    if (batch.size >= step) {
                        onBatch(batch.toList())
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                onBatch(batch.toList())
            }
        }

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? {
            val file = resolveLocalFile(platformAccessRef) ?: return null
            if (!file.isFile || !file.canRead()) return null
            accessRegistry.authorizeSingleFile(file)
            return LocalMediaFsEntry(
                providerFileId = "",
                relativePath = file.name,
                fileName = file.name,
                isDirectory = false,
                sizeBytes = file.length().coerceAtLeast(0L),
                modifiedEpochMs = file.lastModified().coerceAtLeast(0L),
                mimeType = guessMimeType(file.name),
                accessible = true,
            )
        }

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String {
            val target = resolveContainedTargetFile(platformAccessRef, relativePath) ?: return ""
            return computeBoundedHeadTailFingerprint(target)
        }

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? {
            val rootFile = resolveLocalFile(rootAccessRef) ?: return null
            val target = resolveContainedTargetFile(rootAccessRef, asset.relativePath) ?: return null
            if (!target.isFile || !target.canRead()) return null

            if (rootFile.isFile) {
                // Single-file grant authorizes ONLY that exact canonical file.
                accessRegistry.authorizeSingleFile(target)
            } else {
                // Synchronously sync persisted GRANTED directory roots from Room so newly added,
                // disconnected, or revoked roots are reflected immediately before Flow delivery.
                val db = dbProvider?.invoke()
                if (db != null) {
                    runCatching {
                        val roots = runBlocking { db.localMediaDao().getAllRoots() }
                        accessRegistry.updateFromEntities(roots)
                    }
                }
            }
            if (!accessRegistry.isAuthorizedLocalFile(target.path)) {
                return null
            }
            return target.toPath().toUri().toString()
        }
    }

    companion object {
        private const val PREF_DESKTOP_DEVICE_ID = "local_media_desktop_device_id"
        private const val MAX_BATCH_SIZE = 256
        private const val MAX_WALK_DEPTH = 32

        internal fun resolveOrCreateDesktopDeviceId(prefs: PreferencesStore): String {
            val existing = runCatching { prefs.getString(PREF_DESKTOP_DEVICE_ID)?.trim() }.getOrNull()
            if (!existing.isNullOrBlank() && existing.startsWith("desktop-")) {
                return existing
            }
            val created = "desktop-${UUID.randomUUID()}"
            runCatching {
                prefs.edit(commit = true) { putString(PREF_DESKTOP_DEVICE_ID, created) }
            }
            return created
        }

        internal fun resolveLocalFile(rawRef: String): File? {
            val trimmed = rawRef.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
            return DesktopLocalMediaAccessRegistry.resolveLocalFile(trimmed)
        }

        internal fun resolveContainedTargetFile(rootAccessRef: String, relativePath: String): File? {
            val rootFile = resolveLocalFile(rootAccessRef) ?: return null
            val normRel = normalizeRelativePath(relativePath)
            if (rootFile.isFile) {
                if (normRel.contains('/')) return null
                if (normRel.isNotEmpty() && !normRel.equals(rootFile.name, ignoreCase = false)) return null
                return rootFile
            }
            if (!rootFile.isDirectory) return null
            if (normRel.isEmpty()) return null
            val segments = normRel.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
            val rootPath = rootFile.toPath().normalize()
            val candidate = runCatching { File(rootFile, normRel).canonicalFile }.getOrNull() ?: return null
            val candidatePath = candidate.toPath().normalize()
            if (!candidatePath.startsWith(rootPath) || candidatePath == rootPath) return null
            return candidate
        }

        internal fun computeBoundedHeadTailFingerprint(file: File): String {
            if (!file.isFile || !file.canRead()) return ""
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val length = raf.length()
                    if (length < 0L) return@runCatching ""
                    if (length == 0L) {
                        return@runCatching LocalMediaFingerprinter.buildFingerprint(0L, ByteArray(0), ByteArray(0))
                    }
                    val window = LocalMediaFingerprinter.SAMPLE_WINDOW_BYTES
                    val headLen = minOf(length, window.toLong()).toInt()
                    val head = ByteArray(headLen)
                    raf.seek(0L)
                    readFully(raf, head)
                    val tail = if (length > window.toLong()) {
                        val tailLen = minOf(length, window.toLong()).toInt()
                        ByteArray(tailLen).also { buf ->
                            raf.seek(length - tailLen.toLong())
                            readFully(raf, buf)
                        }
                    } else {
                        head
                    }
                    LocalMediaFingerprinter.buildFingerprint(length, head, tail)
                }
            }.getOrDefault("")
        }

        private fun readFully(raf: RandomAccessFile, buf: ByteArray) {
            var offset = 0
            while (offset < buf.size) {
                val n = raf.read(buf, offset, buf.size - offset)
                if (n <= 0) break
                offset += n
            }
        }

        private fun relativizeSafe(rootPath: java.nio.file.Path, childCanonical: File): String = runCatching {
            rootPath.relativize(childCanonical.toPath().normalize()).toString().replace('\\', '/')
        }.getOrDefault("")

        private fun normalizeRelativePath(raw: String): String {
            val replaced = raw.trim().replace('\\', '/')
            if (replaced.isEmpty()) return ""
            return replaced.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
        }

        private fun guessMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa" -> "text/x-ssa"
            else -> ""
        }
    }
}
