package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.localmedia.readLocalDirectory
import com.dialbird.app.localmedia.LocalMediaFileUtils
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
import java.util.UUID
import javax.swing.SwingUtilities
import kotlin.coroutines.cancellation.CancellationException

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
            val rootDir = checkNotNull(resolveLocalFile(platformAccessRef)) { "Invalid local folder" }
            check(rootDir.isDirectory && rootDir.canRead()) { "Local media folder is unavailable" }
            val step = batchSize.coerceIn(1, MAX_BATCH_SIZE)
            val rootPath = rootDir.toPath().normalize()
            val queue = ArrayDeque<Pair<File, Int>>()
            val visitedCanonicalDirs = HashSet<String>()
            queue.add(rootDir to 0)
            visitedCanonicalDirs.add(rootDir.path)
            val batch = ArrayList<LocalMediaFsEntry>(step)
            var seenEntries = 0

            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (dir, depth) = queue.removeFirst()
                check(depth < MAX_WALK_DEPTH) { "Local library folder depth limit exceeded" }
                val children = try {
                    readLocalDirectory(dir, MAX_ENTRIES - seenEntries)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    if (depth == 0 || err is IllegalStateException) throw err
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
                    check(seenEntries < MAX_ENTRIES) { "Local library entry limit exceeded" }
                    currentCoroutineContext().ensureActive()
                    val childPath = child.toPath()
                    // Reject symlinks AND Windows NTFS directory junctions (including intra-root reparse loops).
                    if (Files.isSymbolicLink(childPath) || !DesktopLocalMediaAccessRegistry.isUnlinkedEntry(child)) continue
                    val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                    val childNormPath = childCanonical.toPath().normalize()
                    // Reject junction / reparse-point escapes outside the granted directory root.
                    if (!childNormPath.startsWith(rootPath) || childNormPath == rootPath) continue
                    val relPath = relativizeSafe(rootPath, childCanonical)
                    if (relPath.isEmpty() || !LocalMediaFileUtils.isSafeRelativeMediaPath(relPath)) continue
                    if (childCanonical.isDirectory) {
                        if (!childCanonical.canRead()) {
                            seenEntries++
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
                            seenEntries++
                            queue.add(childCanonical to (depth + 1))
                        }
                    } else if (childCanonical.isFile) {
                        seenEntries++
                        val readable = childCanonical.canRead()
                        batch.add(
                            LocalMediaFsEntry(
                                providerFileId = "",
                                relativePath = relPath,
                                fileName = childCanonical.name,
                                isDirectory = false,
                                sizeBytes = if (readable) childCanonical.length().coerceAtLeast(0L) else 0L,
                                modifiedEpochMs = if (readable) childCanonical.lastModified().coerceAtLeast(0L) else 0L,
                                mimeType = LocalMediaFileUtils.guessMimeType(childCanonical.name),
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
            return LocalMediaFsEntry(
                providerFileId = "",
                relativePath = file.name,
                fileName = file.name,
                isDirectory = false,
                sizeBytes = file.length().coerceAtLeast(0L),
                modifiedEpochMs = file.lastModified().coerceAtLeast(0L),
                mimeType = LocalMediaFileUtils.guessMimeType(file.name),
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

            if (dbProvider != null) {
                if (!SwingUtilities.isEventDispatchThread()) {
                    val roots = try {
                        val db = dbProvider.invoke()
                        runBlocking { db.localMediaDao().getAllRoots() }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Fail closed on DB open or query failure: never fall back to stale cached roots.
                        accessRegistry.clearPersistedRoots()
                        return null
                    }
                    accessRegistry.updateFromEntities(roots)
                } else if (!accessRegistry.hasLoadedPersistedRoots()) {
                    // Never block the Swing EDT with runBlocking; fail closed without a loaded snapshot.
                    return null
                }
                val rootState = accessRegistry.persistedRootStateFor(rootFile)
                if (rootFile.isFile) {
                    if (rootState != null) {
                        if (rootState.scope != LocalMediaRootEntity.SCOPE_SINGLE_FILE ||
                            rootState.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED
                        ) {
                            accessRegistry.revokeSingleFile(target)
                            return null
                        }
                    } else if (!accessRegistry.isAuthorizedTransientSingleFile(target)) {
                        return null
                    }
                } else {
                    if (rootState == null ||
                        rootState.scope != LocalMediaRootEntity.SCOPE_DIRECTORY ||
                        rootState.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED
                    ) {
                        return null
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
        internal const val MAX_ENTRIES = 50_000
        private val deviceIdLock = Any()

        internal fun resolveOrCreateDesktopDeviceId(prefs: PreferencesStore): String = synchronized(deviceIdLock) {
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
            if (relativePath.any { it.code < 0x20 || it == '\u007F' } || ':' in relativePath) return null
            val rootFile = resolveLocalFile(rootAccessRef) ?: return null
            val normRel = normalizeRelativePath(relativePath)
            if (rootFile.isFile) {
                if (normRel.isNotEmpty()) {
                    if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
                    if (normRel.contains('/') || !normRel.equals(rootFile.name, ignoreCase = false)) return null
                }
                return rootFile
            }
            if (!rootFile.isDirectory) return null
            if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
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
                    LocalMediaFileUtils.computeBoundedHeadTailFingerprint(
                        sizeBytes = raf.length(),
                        readAt = { offset, dst ->
                            raf.seek(offset)
                            LocalMediaFileUtils.readFixedPrefixFully(
                                readFn = { b, off, len -> raf.read(b, off, len) },
                                buffer = dst,
                                targetLength = dst.size,
                            )
                        },
                    )
                }
            }.getOrDefault("")
        }

        private fun relativizeSafe(rootPath: java.nio.file.Path, childCanonical: File): String = runCatching {
            rootPath.relativize(childCanonical.toPath().normalize()).toString().replace('\\', '/')
        }.getOrDefault("")

        private fun normalizeRelativePath(raw: String): String {
            val replaced = raw.trim().replace('\\', '/')
            if (replaced.isEmpty()) return ""
            return replaced.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
        }
    }
}
