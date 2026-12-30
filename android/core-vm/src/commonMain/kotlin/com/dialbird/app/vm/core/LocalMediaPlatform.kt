package com.dialbird.app.vm.core

import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalMediaPlatformFs
import com.dialbird.app.localmedia.LocalPermissionStatus
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope

/**
 * User-selected local folder or single-file reference returned by a platform picker (G01).
 */
data class PickedLocalMediaRef(
    val platformAccessRef: String,
    val displayName: String,
)

/**
 * Platform port for read-only local media filesystem access and document pickers (G01).
 *
 * Targets without a persistent folder picker (such as tvOS) set [supportsFolderPicker] to `false`
 * so the UI can offer app-container or paired-host access instead of a dead button.
 */
interface LocalMediaPlatform {
    val platformFs: LocalMediaPlatformFs
    val supportsFolderPicker: Boolean
    val supportsSingleFilePicker: Boolean

    suspend fun pickFolder(): PickedLocalMediaRef? = null

    suspend fun pickSingleFile(): PickedLocalMediaRef? = null

    companion object {
        val NoOp: LocalMediaPlatform = NoOpLocalMediaPlatform
    }
}

/**
 * Safe default [LocalMediaPlatform] for headless tests and platforms without a native picker wired.
 */
object NoOpLocalMediaPlatform : LocalMediaPlatform {
    override val platformFs: LocalMediaPlatformFs = NoOpLocalMediaPlatformFs
    override val supportsFolderPicker: Boolean = false
    override val supportsSingleFilePicker: Boolean = false
}

private object NoOpLocalMediaPlatformFs : LocalMediaPlatformFs {
    override val deviceId: String = "noop"

    override suspend fun probeRoot(
        platformAccessRef: String,
        scope: LocalRootScope,
    ): LocalRootProbeResult = LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)

    override suspend fun enumerateDirectoryBatches(
        platformAccessRef: String,
        batchSize: Int,
        onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
    ) = Unit

    override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? = null

    override suspend fun computeLightweightFingerprint(
        platformAccessRef: String,
        relativePath: String,
        providerFileId: String,
        sizeBytes: Long,
    ): String = ""

    override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? = null
}
