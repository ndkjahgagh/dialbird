package com.dialbird.app

import com.dialbird.app.plex.PlexPartSpan

/** Consume the observed playhead. The declared length never stands in for a missing position. */
internal enum class PlexEndDecision {
    FINISH, NEXT_PART, RETRY, INTERRUPTED;

    companion object {
        fun classify(
            position: Long?, duration: Long?, span: PlexPartSpan? = null,
            transportInterrupted: Boolean = false, retryAvailable: Boolean = false,
        ): PlexEndDecision {
            val length = span?.durationMs ?: duration ?: return INTERRUPTED
            if (position == null || position <= 0 || length <= 0) return INTERRUPTED
            val tolerance = (length / 50).coerceIn(1L, 3_000L)
            if (position in (length - tolerance)..length || (position > length && position - length <= tolerance)) {
                return if (span != null && span.endMs < span.totalMs) NEXT_PART else FINISH
            }
            return if (position < length && transportInterrupted && retryAvailable) RETRY else INTERRUPTED
        }
    }
}
