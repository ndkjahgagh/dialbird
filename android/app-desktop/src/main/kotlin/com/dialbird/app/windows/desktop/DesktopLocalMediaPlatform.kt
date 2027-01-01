package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.localmedia.LocalMediaFileUtils
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import com.dialbird.app.localmedia.computeBoundedHeadTailFingerprint
import com.dialbird.app.localmedia.resolveContainedFile
import com.dialbird.app.localmedia.walkLocalDirectoryBatches
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.PickedLocalMediaRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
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
            walkLocalDirectoryBatches(
                rootDir = rootDir,
                batchSize = batchSize,
                skipEntry = { !DesktopLocalMediaAccessRegistry.isUnlinkedEntry(it.toFile()) },
                onBatch = onBatch,
            )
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

        internal fun resolveLocalFile(rawRef: String): File? =
            DesktopLocalMediaAccessRegistry.resolveLocalFile(rawRef)

        internal fun resolveContainedTargetFile(rootAccessRef: String, relativePath: String): File? {
            val rootFile = resolveLocalFile(rootAccessRef) ?: return null
            return resolveContainedFile(rootFile, relativePath)
        }
    }
}
