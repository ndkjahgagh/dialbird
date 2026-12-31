package com.dialbird.app.vm.core

import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbTestResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PendingNasManifestRemoval(
    val targetId: String,
    val subdir: String,
    val recordingId: String,
) {
    fun encode(): String = JSON.encodeToString(serializer(), this)

    companion object {
        private val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        fun decode(raw: String): PendingNasManifestRemoval? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{")) {
                return runCatching { JSON.decodeFromString(serializer(), trimmed) }
                    .getOrNull()
                    ?.takeIf { it.targetId.isNotEmpty() && it.recordingId.isNotEmpty() }
            }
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

/** Why a platform scheduler rejected a recording; mapped to localized text by [com.dialbird.app.vm.DvrController]. */
enum class DvrScheduleErrorReason {
    WINDOW_ENDED,
    SOURCE_DISABLED,
    CHANNEL_SLOT_TAKEN,
    CONNECTION_OVERLAP,
    DEVICE_LIMIT,
    MODULE_DISABLED,
    OS_SCHEDULER_FAILED,
}

/** Typed scheduling failure: [message] stays English for logs, the UI localizes [reason] instead. */
interface DvrScheduleFailure {
    val reason: DvrScheduleErrorReason

    /** Format argument for [DvrScheduleErrorReason.DEVICE_LIMIT] (the concurrent-recording cap). */
    val limit: Int
}

/** Request-level rejection (conflict, ended window, disabled source). */
class DvrScheduleRejectedException(
    override val reason: DvrScheduleErrorReason,
    message: String,
    override val limit: Int = 0,
) : IllegalArgumentException(message), DvrScheduleFailure

/** Scheduler/environment failure (module disabled, OS task could not be created or started). */
class DvrScheduleUnavailableException(
    override val reason: DvrScheduleErrorReason,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause), DvrScheduleFailure {
    override val limit: Int get() = 0
}

/**
 * D-45: typed failure for a LAN DVR Companion error `code` (a [DvrScheduleErrorReason] name), so remote scheduling
 * failures are localized like local ones; null for an absent or unknown code (older companions, untyped errors).
 */
fun dvrScheduleFailureForCode(code: String?, message: String): Exception? {
    val reason = code?.trim()?.let { raw -> DvrScheduleErrorReason.entries.firstOrNull { it.name == raw } } ?: return null
    return when (reason) {
        DvrScheduleErrorReason.MODULE_DISABLED,
        DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
        -> DvrScheduleUnavailableException(reason, message)
        DvrScheduleErrorReason.DEVICE_LIMIT -> DvrScheduleRejectedException(reason, message, limit = ProviderQuota.DEVICE_LIMIT)
        else -> DvrScheduleRejectedException(reason, message)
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
    /**
     * ID-based alarm/scheduler update for an existing scheduled Auto-DVR recording whose broadcast window shifted (D07).
     * Returns `true` when the platform scheduler updated and armed the new window (including `appliedAlarmRevision`).
     */
    suspend fun retimeAutoDvrRecording(
        recordingId: String,
        newStartMs: Long,
        newEndMs: Long,
        newTitle: String,
        programUid: String,
    ): Boolean = false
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
typealias SmbDvrSecretStore = com.dialbird.app.data.config.SmbDvrSecretStore
