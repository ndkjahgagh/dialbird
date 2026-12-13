package com.dialbird.app.ui.recording

import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import kotlinx.coroutines.delay

internal const val DISPATCHARR_STALE_SCHEDULED_POLL_SEC: Long = 30L
internal const val DISPATCHARR_OPEN_ENDED_POLL_SEC: Long = 60L
internal const val DISPATCHARR_MIN_POLL_COOLDOWN_MS: Long = 2_000L

/**
 * Only the server can declare a file finished. Give it time to finalize, then
 * recheck briefly if a scheduled transition is still missing. Old, stuck
 * records must not keep a background polling loop alive forever, while active
 * open-ended captures and late-starting scheduled rows still poll on a bounded
 * cadence until they finish.
 */
internal fun nextDispatcharrRefreshSeconds(
    rows: List<DispatcharrServerRecording>,
    nowSec: Long,
): Long? = rows.mapNotNull { row ->
    when (row.status) {
        DispatcharrRecordingStatus.SCHEDULED -> {
            if (row.startEpochSec > 0L) {
                val untilStart = row.startEpochSec - nowSec
                when {
                    untilStart > 0L -> untilStart.coerceAtMost(3600L) + 3L
                    untilStart >= -120L -> 10L
                    untilStart >= -300L -> 30L
                    // Missed start transition (>300s past start): fall back to endEpochSec at a
                    // bounded 30s cadence until endEpochSec + 300s so live/finishing rows still refresh.
                    row.endEpochSec > 0L && nowSec <= row.endEpochSec + 300L -> DISPATCHARR_STALE_SCHEDULED_POLL_SEC
                    else -> null
                }
            } else if (row.endEpochSec > 0L && nowSec <= row.endEpochSec + 300L) {
                DISPATCHARR_STALE_SCHEDULED_POLL_SEC
            } else {
                null
            }
        }
        DispatcharrRecordingStatus.RECORDING -> {
            if (row.endEpochSec <= 0L) {
                DISPATCHARR_OPEN_ENDED_POLL_SEC
            } else {
                val untilEnd = row.endEpochSec - nowSec
                when {
                    untilEnd > 0L -> untilEnd.coerceAtMost(3600L) + 3L
                    untilEnd >= -120L -> 10L
                    untilEnd >= -300L -> 30L
                    else -> null
                }
            }
        }
        else -> null
    }
}.minOrNull()

/**
 * Resilient foreground polling loop driven inside `PlatformRepeatWhileStarted`.
 * Recomputes [nextDispatcharrRefreshSeconds] on every iteration so fast-LAN (<16ms)
 * `StateFlow` conflation or `DispatcharrRefreshGate` coalescing cannot silently
 * terminate polling while a scheduled or active server recording is still pending.
 */
internal suspend fun runDispatcharrRefreshLoop(
    recordingsProvider: () -> List<DispatcharrServerRecording>,
    nowSecProvider: () -> Long = { System.currentTimeMillis() / 1_000L },
    delayFn: suspend (Long) -> Unit = { delay(it) },
    onRefresh: () -> Unit,
) {
    while (true) {
        val waitSec = nextDispatcharrRefreshSeconds(recordingsProvider(), nowSecProvider()) ?: break
        delayFn((waitSec * 1_000L).coerceAtLeast(1_000L))
        if (nextDispatcharrRefreshSeconds(recordingsProvider(), nowSecProvider()) == null) break
        onRefresh()
        delayFn(DISPATCHARR_MIN_POLL_COOLDOWN_MS)
    }
}
