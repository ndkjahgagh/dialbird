package com.dialbird.app.vm

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import okio.ByteString.Companion.encodeUtf8

// Only this short-lived player session holds the freshly authorized URL and headers.
class DispatcharrPlayback internal constructor(
    val recording: DispatcharrServerRecording,
    val media: Triple<String, Map<String, String>, String>,
    val profileId: String,
    val progressId: String,
    val startMs: Long,
    val restart: Boolean,
) {
    internal val identity = Any()

    /** The active player owns its original authorization. Only copy finalization
     * metadata from the same recording in the currently authorized server list. */
    fun latestRecording(rows: List<DispatcharrServerRecording>): DispatcharrServerRecording {
        if (recording.status != DispatcharrRecordingStatus.RECORDING) return recording
        val row = rows.firstOrNull {
            it.sourceId == recording.sourceId && it.id == recording.id &&
                it.channelId == recording.channelId && it.startEpochSec == recording.startEpochSec &&
                DispatcharrProgress.canPlay(it)
        } ?: return recording
        return recording.copy(status = row.status, endEpochSec = row.endEpochSec, errorMessage = row.errorMessage)
    }
}

internal object DispatcharrProgress {
    const val TYPE = "dispatcharr_dvr"

    fun scope(sourceId: String, secrets: SourceSecrets): String {
        // Mirror the DVR client's login test. A leftover username alone cannot distinguish
        // two different static tokens. A refreshed JWT for a complete login retains its scope.
        val user = secrets.dispatcharrApiUsername.trim()
            .takeIf { it.isNotEmpty() && secrets.dispatcharrApiPassword.isNotBlank() }
            ?: secrets.dispatcharrApiToken.trim()
        return listOf(sourceId, secrets.dispatcharrUrl.trim(), secrets.dispatcharrProfile.trim(), user)
            .joinToString("") { "${it.length}:$it" }.encodeUtf8().sha256().hex()
    }

    fun id(scope: String, rec: DispatcharrServerRecording): String =
        "$scope:${rec.id}:${rec.channelId}:${rec.startEpochSec}"

    fun canPlay(rec: DispatcharrServerRecording): Boolean =
        rec.id > 0 && rec.sourceId.isNotBlank() && rec.fileUrl.isNotBlank() &&
            (rec.status == DispatcharrRecordingStatus.COMPLETED ||
                rec.status == DispatcharrRecordingStatus.RECORDING || rec.status == DispatcharrRecordingStatus.STOPPED)

    fun bounded(position: Long, duration: Long): Long {
        val limit = if (duration > 0) (duration - 1_000L).coerceAtLeast(0) else Long.MAX_VALUE
        return position.coerceIn(0L, limit).takeIf { it >= 5_000L } ?: 0L
    }

    // Scheduled end time is not a measure of the bytes available during chase play.
    fun available(rec: DispatcharrServerRecording, duration: Long, now: Long): Long {
        if (rec.status != DispatcharrRecordingStatus.RECORDING || rec.startEpochSec <= 0L) return duration
        val elapsed = (now - rec.startEpochSec * 1000L).coerceAtLeast(1L)
        return if (duration > 0L) minOf(duration, elapsed) else elapsed
    }

    fun resume(row: PlaybackProgressEntity?, profile: String, id: String, rewindSec: Int): Long {
        if (row == null || row.profileId != profile || row.itemType != TYPE ||
            row.itemId != id || row.itemKey != PlaybackProgressEntity.buildKey(TYPE, id)
        ) return 0
        val saved = bounded(row.positionMs, row.durationMs)
        return UxPersonalizationAndDiagnosticsController.applyRewindOnResume(saved, rewindSec)
    }

    fun finished(status: DispatcharrRecordingStatus, ended: Boolean, position: Long, duration: Long): Boolean =
        ended && status == DispatcharrRecordingStatus.COMPLETED && duration > 0 &&
            position > 0 && position >= duration - 1_500L && position <= duration + 1_500L

    fun row(id: String, profile: String, position: Long, duration: Long, now: Long) = PlaybackProgressEntity(
        profileId = profile, itemType = TYPE, itemKey = PlaybackProgressEntity.buildKey(TYPE, id),
        itemId = id, title = "", positionMs = bounded(position, duration),
        durationMs = duration.coerceAtLeast(0L), updatedAtEpochMs = now,
    )
}
