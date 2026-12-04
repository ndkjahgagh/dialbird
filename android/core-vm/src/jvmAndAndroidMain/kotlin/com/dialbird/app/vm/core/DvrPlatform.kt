package com.dialbird.app.vm.core

import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbTestResult

data class PendingNasManifestRemoval(
    val targetId: String,
    val subdir: String,
    val recordingId: String,
) {
    fun encode(): String = "$targetId|$subdir|$recordingId"

    companion object {
        fun decode(raw: String): PendingNasManifestRemoval? {
            val first = raw.indexOf('|')
            val last = raw.lastIndexOf('|')
            if (first <= 0 || last <= first) return null
            return PendingNasManifestRemoval(
                targetId = raw.substring(0, first),
                subdir = raw.substring(first + 1, last),
                recordingId = raw.substring(last + 1),
            )
        }
    }
}

/**
 * Platform interface used by [com.dialbird.app.vm.DvrController] so DVR business logic and
 * state management remain free of Android Context / Uri dependencies.
 */
interface DvrPlatform {
    fun putDvrPadding(pre: Int, post: Int)
    fun putCommercialSkipMode(mode: CommercialSkipMode)
    fun putCommercialJumpSec(sec: Int)

    suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording
    suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {}
    fun stopRecordingService(recordingId: String)
    suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult

    fun clearSafTreeUri()
    fun readConfiguredSafTreeUri(): String? = null
    fun isValidContentTreeUri(uriString: String): Boolean =
        uriString.trim().startsWith("content://", ignoreCase = true)
    fun isSafTreeWritable(treeUri: String): Boolean
    fun persistSafTreeUri(treeUri: String): Boolean
    fun saveSafTreeUri(treeUri: String)
    fun describeConfiguredTree(): String?

    fun resolvePlaybackUris(item: Recording): List<String>
    fun isChasePlayReady(item: Recording): Boolean

    fun testSmbConnection(config: SmbDvrConfig): SmbTestResult

    fun isRecordingDeleting(recordingId: String): Boolean = false
    fun isRecordingServiceRunning(recordingId: String): Boolean = false
    fun hasLocalMediaParts(recording: Recording): Boolean = false
    fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> = emptyList()
    fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {}
}

/** The SMB DVR slice of the credential store. */
interface SmbDvrSecretStore {
    fun getSmbDvrConfig(): SmbDvrConfig
    fun setSmbDvrConfig(config: SmbDvrConfig)
    fun clearSmbDvrConfig()
}
