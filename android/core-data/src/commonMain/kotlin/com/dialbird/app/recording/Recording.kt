package com.dialbird.app.recording

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.computeSmbTargetId
import com.dialbird.app.data.db.generateUuid
import kotlinx.coroutines.flow.Flow

object RecordingDetailCodes {
    const val AFTER_BOOT = "AFTER_BOOT"
    const val STOPPED_BY_USER = "STOPPED_BY_USER"
    const val STORAGE_FALLBACK = "STORAGE_FALLBACK"
    const val STREAM_ERROR = "STREAM_ERROR"
    const val NO_SPACE = "NO_SPACE"
    const val COMPLETED = "COMPLETED"
    const val PARTIAL = "PARTIAL"
    const val SCHEDULED = "SCHEDULED"
    const val ACTIVE = "ACTIVE"
    const val ANDROID_LIMIT = "ANDROID_LIMIT"
    const val MISSED_WINDOW = "MISSED_WINDOW"
    const val INTERRUPTED = "INTERRUPTED"
    /** Desktop: capture died mid-window and was resumed into a new part after restart/crash (partial result). */
    const val INTERRUPTED_RESUMED = "INTERRUPTED_RESUMED"
    const val SOURCE_DISABLED = "SOURCE_DISABLED"
    const val PROTECTED_STREAM = "PROTECTED_STREAM"
    const val FAILOVER_RECOVERED = "FAILOVER_RECOVERED"
    const val AFTER_BOOT_LEGACY_MESSAGE = "Open Dialbird to resume this recording after the device restart."

    fun isAfterBoot(item: Recording): Boolean =
        item.detailCode == AFTER_BOOT || item.detail == AFTER_BOOT_LEGACY_MESSAGE
}

enum class RecordingOrigin {
    THIS_DEVICE,
    SMB_NAS,
    DISPATCHARR_SERVER,
}

enum class RecordingTarget {
    THIS_DEVICE,
    DISPATCHARR_SERVER,
}

@Entity(tableName = "recordings", indices = [Index(value = ["channelId", "startMs"], unique = true)])
data class Recording(
    @PrimaryKey val id: String = generateUuid(),
    val channelId: String,
    val sourceId: String,
    val channelTitle: String,
    val groupKey: String,
    val feedKey: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val status: String = SCHEDULED,
    val detail: String = "",
    val safDocumentUri: String? = null,
    @ColumnInfo(defaultValue = "0") val prePaddingMinutes: Int = 0,
    @ColumnInfo(defaultValue = "0") val postPaddingMinutes: Int = 0,
    val detailCode: String? = null,
    val smbRelativePath: String? = null,
    val adMarkersJson: String? = null,
    @ColumnInfo(defaultValue = "0") val failoverCount: Int = 0,
    val originDevice: String? = null,
    val smbTargetId: String? = null,
    /** Strictest guide rating in the recorded window when it was booked; blank when the guide had none. */
    @ColumnInfo(defaultValue = "''") val contentRating: String = "",
    /** Null for manual, imported or legacy bookings whose owner cannot be proved. */
    val autoRuleId: String? = null,
    /** True when the user manually edited a scheduled booking so Auto-DVR retiming does not overwrite it (D07). */
    @ColumnInfo(defaultValue = "0") val userOverridden: Boolean = false,
    /** Stable guide/programme identifier used by Auto-DVR retiming reconciliation (D07). */
    @ColumnInfo(defaultValue = "''") val programUid: String = "",
    /** Monotonic revision of this scheduled window; incremented whenever start/end/padding changes (D07/D05, Room v24). */
    @ColumnInfo(defaultValue = "0") val alarmRevision: Long = 0L,
    /** Highest [alarmRevision] successfully armed with the platform alarm/scheduler (D07/D05, Room v24). */
    @ColumnInfo(defaultValue = "0") val appliedAlarmRevision: Long = 0L,
) {
    companion object {
        const val SCHEDULED = "Scheduled"
        const val ACTIVE = "Recording"
        const val COMPLETE = "Saved"
        const val PARTIAL = "Partial"
        const val FAILED = "Failed"
        const val SKIPPED = "Skipped"
        const val DELETING = "Deleting"
        const val DISMISSED = "Dismissed"
        const val NAS_SHARED_SOURCE_ID = "nas_shared"
        const val PREF_DVR_SAF_TREE_URI = "dvr_saf_tree_uri"
        /** M43: Newline-delimited history of prior custom desktop DVR folder URIs so old recordings remain playable/deletable. */
        const val PREF_DVR_PRIOR_ROOT_URIS = "dvr_prior_root_uris"
        const val CHASE_PLAY_MIN_BYTES = 256L * 1024L
        const val MIN_VALID_TS_BYTES = 188L
    }

    val isSmbStored: Boolean
        get() = !smbRelativePath.isNullOrBlank()

    val origin: RecordingOrigin
        get() = if (isSmbStored) RecordingOrigin.SMB_NAS else RecordingOrigin.THIS_DEVICE

    fun matchesSmbConfig(config: SmbDvrConfig): Boolean {
        if (smbRelativePath.isNullOrBlank() || smbTargetId.isNullOrBlank()) return false
        val currentTargetId = computeSmbTargetId(config) ?: return false
        return smbTargetId == currentTargetId
    }

    val isExternalStorage: Boolean
        get() = !safDocumentUri.isNullOrBlank()

    val effectiveStorageLabel: String
        get() = when {
            isSmbStored -> "NAS (SMB)"
            isExternalStorage -> "External (SAF)"
            else -> "Internal"
        }
}

@Dao
interface RecordingDao {
    @Query("SELECT * FROM recordings WHERE status != 'Dismissed' ORDER BY startMs DESC")
    fun observe(): Flow<List<Recording>>

    // Opt #9: observe only active/imminent rows so quota mirroring doesn't re-emit completed history.
    @Query("SELECT * FROM recordings WHERE status IN ('Scheduled','Recording') AND sourceId != 'nas_shared' ORDER BY startMs ASC")
    fun observePending(): Flow<List<Recording>>

    // H02/H17: recover recordings interrupted by daemon shutdown while their broadcast window is still open.
    @Query("SELECT * FROM recordings WHERE status = 'Partial' AND detailCode IN ('INTERRUPTED','INTERRUPTED_RESUMED') AND endMs > :nowMs AND sourceId != 'nas_shared'")
    suspend fun interruptedRecoverable(nowMs: Long): List<Recording>

    @Query("SELECT * FROM recordings WHERE status != 'Dismissed' ORDER BY startMs DESC")
    suspend fun getAll(): List<Recording>

    // M241: Auto-DVR planner reads dismissed tombstones so deleted scheduled airings stay suppressed.
    @Query("SELECT * FROM recordings ORDER BY startMs DESC")
    suspend fun getAllIncludingDismissed(): List<Recording>

    @Query("SELECT * FROM recordings WHERE id=:id")
    suspend fun find(id: String): Recording?

    /** The row occupying the unique (channelId, startMs) slot, if any. */
    @Query("SELECT * FROM recordings WHERE channelId=:channelId AND startMs=:startMs LIMIT 1")
    suspend fun findBySlot(channelId: String, startMs: Long): Recording?

    @Query("SELECT * FROM recordings WHERE status IN ('Scheduled','Recording') AND sourceId != 'nas_shared'")
    suspend fun pending(): List<Recording>

    @Query("SELECT * FROM recordings WHERE status = 'Scheduled' AND sourceId != 'nas_shared' AND startMs = :boundary")
    suspend fun scheduledAt(boundary: Long): List<Recording>

    @Query("SELECT * FROM recordings WHERE status = 'Deleting'")
    suspend fun deleting(): List<Recording>

    @Insert
    suspend fun insert(record: Recording)

    @Query("UPDATE recordings SET status=:next, detail=:detail WHERE id=:id AND status=:expected")
    suspend fun transition(id: String, expected: String, next: String, detail: String = ""): Int

    @Query("UPDATE recordings SET status=:next, detail=:detail, detailCode=:detailCode WHERE id=:id AND status=:expected")
    suspend fun transitionWithCode(
        id: String,
        expected: String,
        next: String,
        detail: String = "",
        detailCode: String? = null,
    ): Int

    @Query("UPDATE recordings SET safDocumentUri=:safDocumentUri WHERE id=:id")
    suspend fun updateSafDocumentUri(id: String, safDocumentUri: String?): Int

    @Query("UPDATE recordings SET smbRelativePath=:smbRelativePath, smbTargetId=:smbTargetId WHERE id=:id")
    suspend fun updateSmbRelativePath(id: String, smbRelativePath: String?, smbTargetId: String?): Int

    @Query("UPDATE recordings SET smbTargetId=:targetId WHERE id=:id AND (smbTargetId IS NULL OR smbTargetId = '')")
    suspend fun bindCorroboratedSmbTargetId(id: String, targetId: String): Int

    @Query("UPDATE recordings SET adMarkersJson=:adMarkersJson, failoverCount=:failoverCount WHERE id=:id")
    suspend fun updateCaptureMetadata(id: String, adMarkersJson: String?, failoverCount: Int): Int

    // H06: update active sourceId when cross-source failover transfers a recording to a backup account.
    @Query("UPDATE recordings SET sourceId=:sourceId WHERE id=:id AND status = 'Recording'")
    suspend fun updateActiveSourceId(id: String, sourceId: String): Int

    // Recording has no foreign-key CASCADE links and schedulers enforce slot uniqueness via findBySlot;
    // @Upsert preserves Room v10 schema JSON while avoiding silent row deletion on secondary index collisions.
    @Upsert
    suspend fun upsert(record: Recording)

    @Query(
        "UPDATE recordings SET startMs=:startMs, endMs=:endMs, prePaddingMinutes=:prePad, postPaddingMinutes=:postPad, " +
            "alarmRevision = alarmRevision + 1 WHERE id=:id AND status='Scheduled'"
    )
    suspend fun updateScheduledWindow(id: String, startMs: Long, endMs: Long, prePad: Int, postPad: Int): Int

    /** Updates endMs and padding metadata without bumping alarmRevision when startMs is unchanged (D05). */
    @Query(
        "UPDATE recordings SET endMs=:endMs, prePaddingMinutes=:prePad, postPaddingMinutes=:postPad " +
            "WHERE id=:id AND status='Scheduled' AND startMs=:expectedStartMs"
    )
    suspend fun updateScheduledEndAndPadding(
        id: String,
        expectedStartMs: Long,
        endMs: Long,
        prePad: Int,
        postPad: Int,
    ): Int

    /** Auto-DVR guide-shift retiming update: only updates rule-owned scheduled recordings without user override (D07). */
    @Query(
        "UPDATE recordings SET startMs=:startTimeMs, endMs=:endTimeMs, title=:title, programUid=:programUid, " +
            "alarmRevision = alarmRevision + 1 " +
            "WHERE id=:id AND status='Scheduled' AND userOverridden=0"
    )
    suspend fun updateScheduledWindow(
        id: String,
        startTimeMs: Long,
        endTimeMs: Long,
        title: String,
        programUid: String,
    ): Int

    /** Marks the platform OS alarm/scheduler as applied for [revision] when it still matches the current row revision (D07/D05). */
    @Query(
        "UPDATE recordings SET appliedAlarmRevision=:revision " +
            "WHERE id=:id AND alarmRevision=:revision AND appliedAlarmRevision < :revision"
    )
    suspend fun markAlarmRevisionApplied(id: String, revision: Long): Int

    /** Lists scheduled local recordings whose latest window revision has not yet been applied to the platform scheduler (D07/D05). */
    @Query(
        "SELECT * FROM recordings WHERE status = 'Scheduled' AND sourceId != 'nas_shared' " +
            "AND appliedAlarmRevision < alarmRevision ORDER BY startMs ASC"
    )
    suspend fun pendingUnappliedAlarms(): List<Recording>

    @Query("UPDATE recordings SET userOverridden=:overridden WHERE id=:id")
    suspend fun markUserOverridden(id: String, overridden: Boolean = true): Int

    @Query("UPDATE recordings SET title=:title WHERE id=:id AND status='Scheduled'")
    suspend fun updateScheduledTitle(id: String, title: String): Int

    @Query("UPDATE recordings SET contentRating=:rating WHERE id=:id AND status='Scheduled' AND contentRating='' AND startMs=:start AND endMs=:end")
    suspend fun fillScheduledRating(id: String, start: Long, end: Long, rating: String): Int

    @Query("DELETE FROM recordings WHERE id=:id AND autoRuleId=:rule AND status='Dismissed'")
    suspend fun deleteRuleDismissal(id: String, rule: String): Int

    // M51: Remap a scheduled recording's channelId by primary key (safe against chained old1->old2->new3 swaps).
    @Query("UPDATE recordings SET channelId=:newChannelId WHERE id=:id AND status='Scheduled'")
    suspend fun updateScheduledChannelId(id: String, newChannelId: String): Int

    // Confirmation of a scheduled cancellation never authorizes deleting captured media.
    @Query("UPDATE recordings SET status='Deleting' WHERE id=:id AND status='Scheduled'")
    suspend fun claimScheduledCancellation(id: String): Int

    @Query("UPDATE recordings SET status='Deleting' WHERE id=:id AND status != 'Recording' AND status != 'Deleting'")
    suspend fun claimDeleting(id: String): Int

    @Query("UPDATE recordings SET status='Deleting' WHERE id=:id AND sourceId = 'nas_shared' AND status = 'Recording'")
    suspend fun claimDeletingExpiredSharedNas(id: String): Int

    @Query("UPDATE recordings SET status=:restoreStatus WHERE id=:id AND status='Deleting'")
    suspend fun releaseDeleting(id: String, restoreStatus: String): Int

    @Query("DELETE FROM recordings WHERE id=:id AND status != 'Recording'")
    suspend fun deleteIdle(id: String): Int

    // M241: Convert a claimed scheduled recording into a hidden Dismissed tombstone instead of deleting it.
    @Query("UPDATE recordings SET status='Dismissed', detail='', detailCode=NULL WHERE id=:id AND status='Deleting'")
    suspend fun dismissClaimedScheduled(id: String): Int

    @Query("DELETE FROM recordings WHERE channelId=:channelId AND startMs=:startMs AND status='Dismissed'")
    suspend fun deleteDismissedAtSlot(channelId: String, startMs: Long): Int

    @Query("DELETE FROM recordings WHERE status='Dismissed' AND endMs < :beforeEndMs")
    suspend fun pruneExpiredDismissed(beforeEndMs: Long): Int

    @Query("DELETE FROM recordings WHERE id=:id AND sourceId = 'nas_shared'")
    suspend fun deleteSharedIndexCacheRow(id: String): Int

    @Query("DELETE FROM recordings WHERE id=:id AND sourceId = 'nas_shared' AND status = 'Deleting'")
    suspend fun deleteClaimedSharedIndexRow(id: String): Int
}

/** Clip to the requested window. Ends sort before starts at equal timestamps. */
fun peakRecordingConcurrency(
    intervals: List<Pair<Long, Long>>,
    windowStartMs: Long,
    windowEndMs: Long,
): Int {
    if (windowEndMs <= windowStartMs || intervals.isEmpty()) return 0
    val events = ArrayList<Pair<Long, Int>>(intervals.size * 2)
    for ((s, e) in intervals) {
        if (s < windowEndMs && windowStartMs < e) {
            events.add(maxOf(s, windowStartMs) to 1)
            events.add(minOf(e, windowEndMs) to -1)
        }
    }
    if (events.isEmpty()) return 0
    events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
    var active = 0
    var peak = 0
    for ((_, delta) in events) {
        active += delta
        if (active > peak) peak = active
    }
    return peak
}

/** Narrowed (never widened) neighbor-recording window produced by [computeClampedTrimWindow]. */
data class ClampedTrimWindow(
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
) {
    val isEmpty: Boolean get() = endMs <= startMs

    fun hasChangeFrom(target: Recording): Boolean =
        startMs != target.startMs ||
            endMs != target.endMs ||
            prePaddingMinutes != target.prePaddingMinutes ||
            postPaddingMinutes != target.postPaddingMinutes
}

/**
 * Clamps a neighbor-recording padding trim request to narrow (never widen) [target]'s scheduled
 * window and padding minutes.
 */
fun computeClampedTrimWindow(
    target: Recording,
    trimStart: Boolean,
    trimEnd: Boolean,
    requestedStartMs: Long,
    requestedEndMs: Long,
    requestedPrePaddingMinutes: Int,
    requestedPostPaddingMinutes: Int,
): ClampedTrimWindow {
    val effStart = if (trimStart) maxOf(target.startMs, requestedStartMs) else target.startMs
    val effEnd = if (trimEnd) minOf(target.endMs, requestedEndMs) else target.endMs
    val effPre = if (trimStart) {
        DvrPaddingPolicy.clampPre(minOf(target.prePaddingMinutes, requestedPrePaddingMinutes))
    } else {
        target.prePaddingMinutes
    }
    val effPost = if (trimEnd) {
        DvrPaddingPolicy.clampPost(minOf(target.postPaddingMinutes, requestedPostPaddingMinutes))
    } else {
        target.postPaddingMinutes
    }
    return ClampedTrimWindow(
        startMs = effStart,
        endMs = effEnd,
        prePaddingMinutes = effPre,
        postPaddingMinutes = effPost,
    )
}

/** Scheduling conflict classification returned by [detectRecordingOverlapConflict]. */
enum class RecordingOverlapConflict {
    CHANNEL_OVERLAP,
    PROVIDER_QUOTA_EXCEEDED,
    DEVICE_LIMIT_EXCEEDED,
}

/**
 * Checks whether scheduling [candidateRecordingId] on [candidateChannelId] for
 * `[windowStartMs, windowEndMs]` violates same-channel overlap, per-provider account connection
 * quota, or device-wide concurrent recording limit against [pendingRecordings].
 */
fun detectRecordingOverlapConflict(
    pendingRecordings: List<Recording>,
    candidateRecordingId: String,
    candidateChannelId: String,
    windowStartMs: Long,
    windowEndMs: Long,
    accountKey: String,
    accountLimit: Int,
    accountGroupForSource: (String) -> String,
    deviceLimit: Int = ProviderQuota.DEVICE_LIMIT,
): RecordingOverlapConflict? {
    val overlappingAny = pendingRecordings.filter {
        it.id != candidateRecordingId && it.startMs < windowEndMs && windowStartMs < it.endMs
    }
    if (overlappingAny.any { it.channelId == candidateChannelId }) {
        return RecordingOverlapConflict.CHANNEL_OVERLAP
    }
    val accountIntervals = overlappingAny
        .filter { accountGroupForSource(it.sourceId) == accountKey }
        .map { it.startMs to it.endMs }
    if (peakRecordingConcurrency(accountIntervals, windowStartMs, windowEndMs) >= accountLimit) {
        return RecordingOverlapConflict.PROVIDER_QUOTA_EXCEEDED
    }
    val deviceIntervals = overlappingAny.map { it.startMs to it.endMs }
    if (peakRecordingConcurrency(deviceIntervals, windowStartMs, windowEndMs) >= deviceLimit) {
        return RecordingOverlapConflict.DEVICE_LIMIT_EXCEEDED
    }
    return null
}
