package com.dialbird.app.ui.recording

import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording

/**
 * Only the server can declare a file finished. Give it time to finalize, then
 * recheck briefly if a scheduled transition is still missing. Old, stuck
 * records must not keep a background polling loop alive.
 */
internal fun nextDispatcharrRefreshSeconds(
    rows: List<DispatcharrServerRecording>,
    nowSec: Long,
): Long? = rows.mapNotNull { row ->
    val boundary = when (row.status) {
        DispatcharrRecordingStatus.SCHEDULED -> row.startEpochSec
        DispatcharrRecordingStatus.RECORDING -> row.endEpochSec
        else -> return@mapNotNull null
    }
    if (boundary <= 0L) return@mapNotNull null
    val until = boundary - nowSec
    when {
        until > 0L -> until.coerceAtMost(3600L) + 3L
        until >= -120L -> 10L
        until >= -300L -> 30L
        else -> null
    }
}.minOrNull()
